package com.thexcoder.orderflow

import android.net.Uri
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.thexcoder.orderflow.core.ActivityFilter
import com.thexcoder.orderflow.core.ActivityEvent
import com.thexcoder.orderflow.core.EventType
import com.thexcoder.orderflow.core.OrderStatus
import com.thexcoder.orderflow.data.RecentOrder
import com.thexcoder.orderflow.ui.AppActions
import com.thexcoder.orderflow.ui.AppUiState
import com.thexcoder.orderflow.ui.EmployeeDraft
import com.thexcoder.orderflow.ui.OrderFlowApp
import com.thexcoder.orderflow.ui.OrdersScreen
import com.thexcoder.orderflow.ui.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** UI guards supplement, and do not replace, repository authentication checks. */
class UiWorkflowTest {
    @get:Rule val compose = createComposeRule()

    @Test fun directActivityNavigationWithoutPinShowsPinGate() {
        compose.setContent {
            OrderFlowApp(AppUiState(loading = false, screen = Screen.ACTIVITY, adminConfigured = true, adminAuthenticated = false, deviceId = "PRIVATE-DEVICE-ID"), RecordingActions())
        }
        compose.onNodeWithText("Admin PIN").assertExists()
        compose.onNodeWithText("Export Device Activity Log").assertDoesNotExist()
        compose.onNodeWithText("Device ID: PRIVATE-DEVICE-ID").assertDoesNotExist()
    }

    @Test fun initialSetupRequiresMatchingSixDigitPin() {
        val actions = RecordingActions()
        compose.setContent { OrderFlowApp(AppUiState(loading = false, screen = Screen.ADMIN_PIN), actions) }
        compose.onNodeWithText("Create PIN").assertIsNotEnabled()
        compose.onNodeWithText("New admin PIN").performTextInput("123456")
        compose.onNodeWithText("Confirm PIN").performTextInput("654321")
        compose.onNodeWithText("Create PIN").assertIsNotEnabled()
    }

    @Test fun employeeWelcomeIncludesManualLogoutAndCreateOrder() {
        val actions = RecordingActions()
        compose.setContent { OrderFlowApp(AppUiState(loading = false, screen = Screen.ORDERS, username = "John", storageUri = "content://orders"), actions) }
        compose.onNodeWithText("Welcome, John").assertExists()
        compose.onNodeWithText("New order").assertIsEnabled()
        compose.onNodeWithText("Log out").performClick()
        assertTrue(actions.loggedOut)
    }

    @Test fun developerBarcodeHiddenInProductionLogin() {
        compose.setContent { OrderFlowApp(AppUiState(loading = false, screen = Screen.LOGIN, developerMode = false), RecordingActions()) }
        compose.onNodeWithText("Scan employee barcode").assertExists()
        compose.onNodeWithText("Simulate Test Barcode").assertDoesNotExist()
    }

    @Test fun developerBarcodeUsesSimulationAction() {
        val actions = RecordingActions()
        compose.setContent { OrderFlowApp(AppUiState(loading = false, screen = Screen.LOGIN, developerMode = true, adminConfigured = true), actions) }
        compose.onNodeWithText("Simulate Test Barcode").performScrollTo().performClick()
        assertTrue(actions.testBarcode)
    }

    @Test fun adminExportRequiresExplicitInitiation() {
        val actions = RecordingActions()
        compose.setContent { OrderFlowApp(AppUiState(loading = false, screen = Screen.ACTIVITY, adminConfigured = true, adminAuthenticated = true, deviceModel = "Google Pixel 4a", deviceId = "device-one"), actions) }
        assertEquals(0, actions.exportRequests)
        compose.onNodeWithText("Export Device Activity Log").performClick()
        assertEquals(1, actions.exportRequests)
    }

    @Test fun outsideTapClearsFocusAndKeepsTextAndButtonsWorking() {
        val actions = RecordingActions()
        compose.setContent {
            OrderFlowApp(AppUiState(loading = false, screen = Screen.ORDERS, username = "John"), actions)
        }
        val search = compose.onNodeWithText("Search order number")
        search.assertIsNotFocused()
        search.performTouchInput { click() }.performTextInput("ord123")
        search.assertIsFocused()
        compose.onNodeWithText("Welcome, John").performTouchInput { click() }
        search.assertIsNotFocused().assertTextContains("ord123")
        search.performTouchInput { click() }.assertIsFocused()
        compose.onNodeWithText("Log out").performTouchInput { click() }
        assertTrue(actions.loggedOut)
        search.assertIsNotFocused().assertTextContains("ord123")
    }

    @Test fun newOrderFormTransfersFocusAndSubmitsDraft() {
        val actions = RecordingActions()
        compose.setContent {
            OrderFlowApp(AppUiState(loading = false, screen = Screen.ORDERS, username = "John"), actions)
        }
        compose.onNodeWithText("New order").performClick()
        val number = compose.onNodeWithText("Order number")
        val note = compose.onNodeWithText("Initial note (optional)")
        number.assertIsNotFocused()
        number.performTouchInput { click() }.performTextInput("ord321")
        number.assertIsFocused()
        note.performTouchInput { click() }.performTextInput("Initial note")
        note.assertIsFocused()
        number.assertIsNotFocused().assertTextContains("ord321")
        compose.onNodeWithText("Create order").performTouchInput { click() }
        assertEquals("ord321" to "Initial note", actions.createdOrder)
        note.assertIsNotFocused().assertTextContains("Initial note")
    }

    @Test fun newOrderScanButtonHasLargeTapSurfaceAndPreservesDraftOnCancel() {
        compose.setContent {
            OrderFlowApp(AppUiState(loading = false, screen = Screen.ORDERS, username = "John"), RecordingActions())
        }
        compose.onNodeWithText("New order").performClick()
        val number = compose.onNodeWithText("Order number")
        val note = compose.onNodeWithText("Initial note (optional)")
        val scan = compose.onNode(hasText("SCAN") and hasAnyAncestor(isDialog()))
        scan.assertWidthIsAtLeast(100.dp).assertHeightIsEqualTo(72.dp)
        number.assertWidthIsAtLeast(120.dp)
        val fieldBounds = number.fetchSemanticsNode().boundsInRoot
        val scanBounds = scan.fetchSemanticsNode().boundsInRoot
        assertTrue(fieldBounds.right < scanBounds.left)
        assertEquals(fieldBounds.center.y, scanBounds.center.y, 2f)

        number.performTextInput("ord321")
        note.performTextInput("Keep this note")
        scan.performTouchInput { click(Offset(8.dp.toPx(), center.y)) }
        compose.onNodeWithText("Scan order number").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        number.assertTextContains("ord321")
        note.assertTextContains("Keep this note")
    }

    @Test fun recentDropdownKeepsSearchAndOpensAnUnfilteredClosedOrder() {
        val actions = RecordingActions()
        val recent = listOf(
            RecentOrder("prod:ord456", "ord456", 2_000, EventType.ORDER_SESSION_CLOSED.name, "UTC"),
            RecentOrder("prod:ord123", "ord123", 1_000, EventType.PHOTO_ADDED.name, "UTC")
        )
        compose.setContent {
            OrderFlowApp(AppUiState(loading = false, screen = Screen.ORDERS, username = "John", orders = recent), actions)
        }
        val search = compose.onNodeWithText("Search order number")
        search.performTouchInput { click() }.performTextInput("123")
        search.assertIsFocused()
        compose.onNodeWithText("ord456").assertDoesNotExist()
        compose.onNodeWithContentDescription("Recent orders").performTouchInput { click() }
        search.assertIsNotFocused().assertTextContains("123")
        compose.onNodeWithText("Last action: Order session closed").assertExists()
        compose.onNodeWithText("ord456").performClick()
        assertEquals("ord456", actions.openedOrder)
        search.assertTextContains("123").assertIsNotFocused()
    }

    @Test fun orderSearchFiltersAsTypedAndSubmitsOnlyFromTheKeyboard() {
        val actions = RecordingActions()
        val recent = listOf("99123", "12367", "12345").mapIndexed { index, number ->
            RecentOrder("prod:$number", number, (3 - index) * 1000L, EventType.ORDER_CREATED.name, "UTC")
        }
        compose.setContent {
            OrderFlowApp(AppUiState(loading = false, screen = Screen.ORDERS, username = "John",
                storageUri = "content://orders", orders = recent), actions)
        }
        val search = compose.onNodeWithText("Search order number")
        search.performTextInput("123")
        assertTrue(actions.submittedSearches.isEmpty())
        search.performImeAction()
        assertEquals(listOf("123"), actions.submittedSearches)
        search.assertIsNotFocused()
        val bounds = recent.map { compose.onNodeWithText(it.orderNumber).fetchSemanticsNode().boundsInRoot.top }
        assertEquals(bounds.sorted(), bounds)
        search.performTextReplacement("00000")
        compose.onNodeWithText("No matching orders").assertExists()
        assertEquals(listOf("123"), actions.submittedSearches)
    }

    @Test fun scannerPopulatesSearchAndSubmitsOnlyTheFirstCallback() {
        val actions = RecordingActions()
        compose.setContent {
            OrdersScreen(AppUiState(loading = false, screen = Screen.ORDERS, username = "John",
                storageUri = "content://orders"), actions) { _, onBarcode, _ ->
                Button(onClick = { onBarcode("12345"); onBarcode("99999") }) { Text("Deliver barcode") }
            }
        }
        compose.onNodeWithText("SCAN").performClick()
        compose.onNodeWithText("Deliver barcode").performClick()
        compose.onNodeWithText("Search order number").assertTextContains("12345")
        assertEquals(listOf("12345"), actions.submittedSearches)
        compose.onNodeWithText("Deliver barcode").assertDoesNotExist()
    }

    @Test fun orderSearchHasScanBesideRecentOrdersAndKeepsQueryOnCancel() {
        val actions = RecordingActions()
        compose.setContent {
            OrderFlowApp(AppUiState(loading = false, screen = Screen.ORDERS, username = "John",
                storageUri = "content://orders"), actions)
        }
        val search = compose.onNodeWithText("Search order number")
        val recent = compose.onNodeWithContentDescription("Recent orders")
        val scan = compose.onNodeWithText("SCAN")
        search.assertWidthIsAtLeast(120.dp)
        scan.assertWidthIsAtLeast(100.dp).assertHeightIsEqualTo(72.dp)
        val searchBounds = search.fetchSemanticsNode().boundsInRoot
        val recentBounds = recent.fetchSemanticsNode().boundsInRoot
        val scanBounds = scan.fetchSemanticsNode().boundsInRoot
        assertTrue(searchBounds.right < recentBounds.left && recentBounds.right < scanBounds.left)
        assertEquals(recentBounds.center.y, scanBounds.center.y, 2f)

        search.performTextInput("ord321")
        scan.performTouchInput { click(Offset(8.dp.toPx(), center.y)) }
        compose.onNodeWithText("Scan order number").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        search.assertTextContains("ord321").assertIsNotFocused()
        recent.performClick()
        compose.onNodeWithText("No orders available").assertIsDisplayed()
    }

    @Test fun orderSearchKeepsTheFieldWideOnCompactScreens() {
        compose.setContent {
            Box(Modifier.width(320.dp)) {
                OrderFlowApp(AppUiState(loading = false, screen = Screen.ORDERS, username = "John",
                    storageUri = "content://orders"), RecordingActions())
            }
        }
        val search = compose.onNodeWithText("Search order number").assertWidthIsAtLeast(280.dp)
        val scan = compose.onNodeWithText("SCAN").assertIsDisplayed()
        val recent = compose.onNodeWithContentDescription("Recent orders").assertIsDisplayed()
        assertTrue(search.getBoundsInRoot().bottom < scan.getBoundsInRoot().top)
        assertTrue(recent.getBoundsInRoot().right < scan.getBoundsInRoot().left)
    }

    @Test fun orderStatusBadgesAndFilterWorkTogetherWithSearch() {
        val orders = listOf(
            RecentOrder("prod:ord123", "ord123", 4_000, null, "UTC", OrderStatus.IN_PROGRESS, "Alice"),
            RecentOrder("prod:ord124", "ord124", 3_000, null, "UTC", OrderStatus.CLOSED, "Bea"),
            RecentOrder("prod:ord125", "ord125", 2_000, null, "UTC", OrderStatus.INTERRUPTED, "Chen"),
            RecentOrder("prod:ship123", "ship123", 1_000, null, "UTC", OrderStatus.CLOSED, "Dani")
        )
        compose.setContent {
            OrderFlowApp(AppUiState(loading = false, screen = Screen.ORDERS, username = "John",
                storageUri = "content://orders", orders = orders), RecordingActions())
        }

        val list = compose.onNode(hasScrollToIndexAction())
        val badges = listOf("ord123" to "In Progress", "ord124" to "Closed", "ord125" to "Interrupted")
        badges.forEach { (number, status) ->
            val order = orders.first { it.orderNumber == number }
            list.performScrollToNode(hasText(number))
            compose.onNode(hasText(number) and hasText(status) and hasText("Last employee: ${order.lastEmployee}") and
                hasText("Last activity: 1970-01-01", substring = true)).assertIsDisplayed()
        }

        list.performScrollToNode(hasText("Search order number"))
        val search = compose.onNodeWithText("Search order number")
        search.performTextInput("ORD")
        list.performScrollToNode(hasText("All Orders ▾"))
        compose.onNodeWithText("All Orders ▾").performClick()
        compose.onNode(hasText("Closed") and hasAnyAncestor(isPopup())).performClick()

        search.assertTextContains("ORD").assertIsNotFocused()
        list.performScrollToNode(hasText("ord124"))
        compose.onNodeWithText("1 order").assertExists()
        compose.onNode(hasText("ord124") and hasText("Closed")).assertIsDisplayed()
        compose.onNodeWithText("ord123").assertDoesNotExist()
        compose.onNodeWithText("ord125").assertDoesNotExist()
        compose.onNodeWithText("ship123").assertDoesNotExist()
    }

    @Test fun closeOrderActionsFitAndKeepTheirSeparateBehaviors() {
        val actions = RecordingActions()
        compose.setContent {
            OrderFlowApp(AppUiState(loading = false, screen = Screen.ORDER, username = "John", orderNumber = "ord321"), actions)
        }
        val close = compose.onNode(hasText("Close Order") and hasClickAction())
        val cancel = compose.onNodeWithText("Cancel")
        val cancelSession = compose.onNodeWithText("Mark session cancelled")
        openCloseOrderDialog()
        compose.onNodeWithText("Order number: ord321").performScrollTo().assertIsDisplayed()

        val buttons = listOf(close, cancel, cancelSession)
        buttons.forEach { button ->
            button.assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(56.dp)
            assertEquals(button.getUnclippedBoundsInRoot(), button.getBoundsInRoot())
        }
        val primaryBounds = close.getBoundsInRoot()
        val cancelBounds = cancel.getBoundsInRoot()
        val cancelSessionBounds = cancelSession.getBoundsInRoot()
        assertTrue(primaryBounds.bottom < cancelBounds.top)
        assertTrue(cancelBounds.bottom < cancelSessionBounds.top)
        listOf(cancelBounds, cancelSessionBounds).forEach { bounds ->
            assertEquals(primaryBounds.left, bounds.left)
            assertEquals(primaryBounds.right, bounds.right)
        }

        cancel.performTouchInput { click(Offset(8.dp.toPx(), center.y)) }
        close.assertDoesNotExist()
        assertTrue(actions.closeRequests.isEmpty())
        openCloseOrderDialog()
        cancelSession.performTouchInput { click(Offset(8.dp.toPx(), center.y)) }
        close.assertDoesNotExist()
        assertEquals(listOf(true), actions.closeRequests)
        openCloseOrderDialog()
        close.performTouchInput { doubleClick(Offset(8.dp.toPx(), center.y)) }
        close.assertDoesNotExist()
        assertEquals(listOf(true, false), actions.closeRequests)
    }

    @Test fun closeOrderRemainsVisibleAfterEditingANote() {
        compose.setContent {
            OrderFlowApp(AppUiState(loading = false, screen = Screen.ORDER, username = "John", orderNumber = "ord321"), RecordingActions())
        }
        compose.onNodeWithText("Add note").performClick()
        compose.onNodeWithText("Note").performTouchInput { click() }.performTextInput("Draft note")
        compose.onNodeWithText("Cancel").performClick()
        openCloseOrderDialog()
        compose.onNode(hasText("Close Order") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("Mark session cancelled").assertIsDisplayed()
    }

    private fun openCloseOrderDialog() {
        val trigger = hasText("Close order session")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(trigger)
        compose.onNode(trigger).performClick()
    }

    @Test fun orderHistoryLoadsThumbnailAndCanRetryThenOpenThePhoto() {
        val actions = RecordingActions()
        val event = ActivityEvent(
            eventType = EventType.PHOTO_ADDED.name, timestampUtc = 1_000, timezoneId = "UTC",
            username = "John", employeeId = "john", deviceId = "phone-a", deviceModel = "Pixel 4a",
            orderNumber = "ord321", orderSessionId = "session", details = "Photo: ord321-1.jpg",
            photoFilename = "photos/phone-a/ord321-1.jpg"
        )
        compose.setContent {
            OrderFlowApp(AppUiState(loading = false, screen = Screen.ORDER, username = "John",
                orderNumber = "ord321", orderEvents = listOf(event)), actions)
        }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Photo added"))
        compose.onNodeWithText("Photo unavailable").assertIsDisplayed()
        compose.onNodeWithText("Photo: photos/phone-a/ord321-1.jpg").assertDoesNotExist()
        compose.onNodeWithText("Photo: ord321-1.jpg").assertDoesNotExist()

        compose.runOnIdle { actions.thumbnail = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888) }
        compose.onNodeWithText("Retry photo").performClick()
        compose.onNodeWithContentDescription("Order photo thumbnail").assertIsDisplayed().performClick()
        assertEquals(event.eventId, actions.viewedPhoto)
    }

    @Test fun adminSoundEffectsToggleCanTurnOffTheDefaultEnabledSetting() {
        val actions = RecordingActions()
        compose.setContent {
            OrderFlowApp(AppUiState(loading = false, screen = Screen.ADMIN, adminAuthenticated = true), actions)
        }
        compose.onNodeWithText("Sound Effects").performScrollTo().performClick()
        assertEquals(false, actions.soundEffectsRequested)
    }

    private class RecordingActions : AppActions {
        var loggedOut = false
        var soundEffectsRequested: Boolean? = null
        var testBarcode = false
        var exportRequests = 0
        var createdOrder: Pair<String, String>? = null
        var openedOrder: String? = null
        val submittedSearches = mutableListOf<String>()
        val closeRequests = mutableListOf<Boolean>()
        var thumbnail: Bitmap? = null
        var viewedPhoto: String? = null
        override fun dismissMessage() {}
        override fun navigate(screen: Screen) {}
        override fun back() {}
        override fun authenticateAdmin(pin: String) {}
        override fun logoutAdmin() {}
        override fun editEmployee(id: String?) {}
        override fun updateEmployeeDraft(transform: (EmployeeDraft) -> EmployeeDraft) {}
        override fun scanEmployeeBarcode() {}
        override fun acceptEmployeeBarcode(barcode: String) {}
        override fun saveEmployee() {}
        override fun setDeveloperMode(enabled: Boolean) {}
        override fun setSoundEffectsEnabled(enabled: Boolean) { soundEffectsRequested = enabled }
        override fun setStorage(uri: Uri) {}
        override fun beginStorageSelection() {}
        override fun loginBarcode(barcode: String) {}
        override fun simulateTestBarcode() { testBarcode = true }
        override fun logout() { loggedOut = true }
        override fun createOrder(number: String, initialNote: String) { createdOrder = number to initialNote }
        override fun clearCreateOrderError() {}
        override fun openOrder(number: String) { openedOrder = number }
        override fun submitOrderSearch(query: String, scanned: Boolean) { submittedSearches += query }
        override fun orderNumberScanned() {}
        override fun closeOrder(cancel: Boolean) { closeRequests += cancel }
        override fun addNote(note: String) {}
        override fun importPhoto(uri: Uri) {}
        override suspend fun loadPhotoThumbnail(eventId: String, maxEdge: Int) =
            thumbnail ?: error("Photo unavailable")
        override fun viewPhoto(eventId: String) { viewedPhoto = eventId }
        override fun dismissPhoto() {}
        override fun refreshOrders() {}
        override fun filterActivity(filter: ActivityFilter) {}
        override fun loadMoreActivity() {}
        override fun beginExport(): String? { exportRequests++; return null }
        override fun exportActivity(uri: Uri?) {}
        override fun simulateMidnight() {}
    }
}
