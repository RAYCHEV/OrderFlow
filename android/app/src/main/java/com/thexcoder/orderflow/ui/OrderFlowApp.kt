package com.thexcoder.orderflow.ui

import android.net.Uri
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import com.thexcoder.orderflow.data.PhotoStatus
import com.thexcoder.orderflow.data.OrderPerformance
import androidx.compose.foundation.Image
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.thexcoder.orderflow.R
import com.thexcoder.orderflow.core.ActivityEvent
import com.thexcoder.orderflow.core.ActivityFilter
import com.thexcoder.orderflow.core.EventType
import com.thexcoder.orderflow.core.OrderStatus
import com.thexcoder.orderflow.core.formatTimestamp
import com.thexcoder.orderflow.data.RecentOrder
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val OrderFlowColors = lightColorScheme(
    primary = Color(0xFF006B60), onPrimary = Color.White,
    primaryContainer = Color(0xFF9DF2DF), onPrimaryContainer = Color(0xFF002019),
    secondary = Color(0xFF48645D), background = Color(0xFFF5F8F5),
    surface = Color(0xFFFCFDF9), surfaceVariant = Color(0xFFE1EBE5)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OrderFlowApp(state: AppUiState, actions: AppActions, dataverseActions: DataverseActions? = null) {
    MaterialTheme(colorScheme = OrderFlowColors) {
        val dismissKeyboard = rememberKeyboardDismissal()
        LaunchedEffect(state.screen) { dismissKeyboard() }
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(state.message) {
            state.message?.let {
                snackbar.showSnackbar(it, duration = SnackbarDuration.Long)
                actions.dismissMessage()
            }
        }
        val title = when (state.screen) {
            Screen.LOGIN -> "OrderFlow"
            Screen.ORDERS -> "Orders"
            Screen.ORDER -> state.orderNumber ?: "Order"
            Screen.ADMIN_PIN -> if (state.adminConfigured) "Administrator" else "Set up administrator"
            Screen.ADMIN -> "Admin dashboard"
            Screen.EMPLOYEES -> "Manage Employees"
            Screen.EMPLOYEE_EDITOR -> if (state.employeeDraft?.id == null) "Add employee" else "Edit employee"
            Screen.EMPLOYEE_SCANNER -> "Scan barcode for employee"
            Screen.ACTIVITY -> "Device Activity Log"
            Screen.DIAGNOSTICS -> "Diagnostics"
            Screen.DATAVERSE -> "Dataverse settings"
            Screen.SCANNER -> "Scan employee barcode"
            Screen.CAMERA -> "Add photograph"
        }
        KeyboardDismissArea { keyboardArea ->
            Scaffold(
                modifier = keyboardArea,
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    TopAppBar(
                        title = { Text(title, fontWeight = FontWeight.SemiBold) },
                        navigationIcon = {
                            if (state.screen !in setOf(Screen.LOGIN, Screen.ORDERS, Screen.CAMERA)) {
                                TextButton(onClick = actions::back, enabled = !state.busy) { Text("Back") }
                            }
                        },
                        actions = {
                            if (state.screen == Screen.LOGIN || state.screen == Screen.ORDERS) {
                                TextButton(onClick = { actions.navigate(Screen.ADMIN_PIN) }, enabled = !state.busy) { Text("Admin") }
                            }
                        }
                    )
                },
                snackbarHost = { SnackbarHost(snackbar) }
            ) { insets ->
                Column(Modifier.fillMaxSize().padding(insets).imePadding()) {
                    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (state.developerSession) {
                        Surface(color = Color(0xFFFFE2A2), modifier = Modifier.fillMaxWidth()) {
                            Text("DEVELOPER TEST SESSION · Private test data", modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (state.loading) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    } else {
                        if (state.screen.requiresAdmin && !state.adminAuthenticated) {
                            AdminPinScreen(state, actions)
                        } else when (state.screen) {
                            Screen.LOGIN -> LoginScreen(state, actions)
                            Screen.ORDERS -> OrdersScreen(state, actions)
                            Screen.ORDER -> OrderScreen(state, actions)
                            Screen.ADMIN_PIN -> AdminPinScreen(state, actions)
                            Screen.ADMIN -> AdminScreen(state, actions)
                            Screen.EMPLOYEES -> EmployeesScreen(state, actions)
                            Screen.EMPLOYEE_EDITOR -> EmployeeEditor(state, actions)
                            Screen.EMPLOYEE_SCANNER -> CameraScreen(
                                scanning = true, busy = state.busy, onBarcode = actions::acceptEmployeeBarcode,
                                onCancel = actions::back, singleBarcode = true
                            )
                            Screen.ACTIVITY -> ActivityScreen(state, actions)
                            Screen.DIAGNOSTICS -> DiagnosticsScreen(state)
                            Screen.DATAVERSE -> if (dataverseActions != null) DataverseScreen(dataverseActions)
                            Screen.SCANNER -> CameraScreen(true, state.busy, actions::loginBarcode, actions::back)
                            Screen.CAMERA -> CameraScreen(
                                scanning = false,
                                busy = state.busy,
                                onBarcode = actions::loginBarcode,
                                onCancel = actions::back,
                                queueSize = state.photoQueueSize,
                                onCapture = actions::capturePhoto,
                                photoStatus = { PhotoQueueStatus(state, actions, thumbnails = true) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LoginScreen(state: AppUiState, actions: AppActions) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("A clear history.\nEvery order.", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(20.dp))
        Text("Scan your registered employee barcode to start your working day. Your session stays active until local midnight.", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(28.dp))
        Button(onClick = { actions.navigate(Screen.SCANNER) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Scan employee barcode") }
        if (!state.adminConfigured) {
            Spacer(Modifier.height(16.dp))
            InfoCard("First use", "Set up the administrator PIN, choose an orders folder, and register employee barcodes.")
            TextButton(onClick = { actions.navigate(Screen.ADMIN_PIN) }, modifier = Modifier.fillMaxWidth()) { Text("Set up administrator") }
        }
        if (state.developerMode) {
            Spacer(Modifier.height(24.dp))
            InfoCard("Developer Mode", "Test User activity and orders stay in private test storage.")
            OutlinedButton(onClick = actions::simulateTestBarcode, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("Simulate Test Barcode") }
        }
        Spacer(Modifier.height(32.dp))
        Text(state.deviceModel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun OrdersScreen(
    state: AppUiState,
    actions: AppActions,
    scanOrder: @Composable (Boolean, (String) -> Unit, () -> Unit) -> Unit = { busy, onBarcode, onDismiss ->
        OrderBarcodeScannerDialog(busy, onBarcode, onDismiss)
    }
) {
    val dismissKeyboard = rememberKeyboardDismissal()
    var query by rememberSaveable { mutableStateOf("") }
    var statusFilter by rememberSaveable { mutableStateOf<OrderStatus?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var scanningSearch by rememberSaveable { mutableStateOf(false) }
    val failedPhotoOrders = state.failedPhotoOrders.filter { it.startsWith(if (state.developerSession) "dev:" else "prod:") }
    val orders = remember(state.orders, query, statusFilter) {
        OrderPerformance.measure("partial_filter") {
            val search = query.trim()
            if (search.isEmpty() && statusFilter == null) state.orders
            else state.orders.filter { order ->
                order.orderNumber.contains(search, ignoreCase = true) && (statusFilter == null || order.status == statusFilter)
            }
        }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("Welcome, ${state.username.orEmpty()}", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                    Text("Your working day", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = actions::logout, enabled = !state.busy) { Text("Log out") }
            }
        }
        if (state.storageUri == null && !state.developerSession) item { InfoCard("Orders folder needed", "Ask an administrator to select the local orders folder before creating orders.") }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { dismissKeyboard(); actions.clearCreateOrderError(); creating = true }, enabled = !state.busy, modifier = Modifier.weight(1f)) { Text("New order") }
                OutlinedButton(onClick = actions::refreshOrders, enabled = !state.busy) { Text("Refresh") }
            }
        }
        if (failedPhotoOrders.isNotEmpty()) {
            item { Text("Failed photos on this device", style = MaterialTheme.typography.titleSmall) }
            items(failedPhotoOrders, key = { "photo-$it" }) { key ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(key.substringAfter(':'), modifier = Modifier.weight(1f))
                    TextButton(onClick = { actions.retryPhotos(key) }) { Text("Retry photos") }
                }
            }
        }
        item {
            OrderSearch(
                query = query, onQueryChange = { query = it }, recent = state.orders, busy = state.busy,
                onScan = { scanningSearch = true },
                onSubmit = { actions.submitOrderSearch(it) },
                onSelect = actions::openOrder
            )
        }
        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                OrderStatusFilter(statusFilter, onSelect = { statusFilter = it })
                Text("${orders.size} order${if (orders.size == 1) "" else "s"}",
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (state.orders.isNotEmpty()) {
                Text("Statuses reflect activity available on this device.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (orders.isEmpty()) item {
            if (state.orders.isEmpty()) {
                InfoCard("No orders yet", "Create an order, or refresh to discover orders synchronized into the selected folder.")
            } else {
                InfoCard("No matching orders", "Change the search or status filter.")
            }
        }
        items(orders, key = { it.key }) { order ->
            Card(onClick = { dismissKeyboard(); actions.openOrder(order.orderNumber) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(order.orderNumber, modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        OrderStatusBadge(order.status)
                    }
                    Text("Last employee: ${order.lastEmployee ?: "Unknown"}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Last activity: ${displayDate(order.updatedAtUtc, order.timezoneId ?: ZoneId.systemDefault().id)}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (state.developerSession) item { OutlinedButton(onClick = actions::simulateMidnight, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("Simulate midnight expiration") } }
        item { Spacer(Modifier.height(20.dp)) }
    }
    if (creating) CreateOrderDialog(
        state = state,
        onDismiss = { actions.clearCreateOrderError(); creating = false },
        onCreate = actions::createOrder,
        onOpenExisting = actions::openOrder,
        onBarcodeAccepted = actions::orderNumberScanned
    )
    if (scanningSearch) {
        scanOrder(state.busy, { value ->
            if (scanningSearch) {
                scanningSearch = false
                query = value
                dismissKeyboard()
                actions.submitOrderSearch(value, scanned = true)
            }
        }, { scanningSearch = false })
    }
}

private val OrderStatus.label: String
    get() = when (this) {
        OrderStatus.IN_PROGRESS -> "In Progress"
        OrderStatus.CLOSED -> "Closed"
        OrderStatus.INTERRUPTED -> "Interrupted"
        OrderStatus.UNAVAILABLE -> "Status unavailable"
    }

@Composable
private fun OrderStatusFilter(selected: OrderStatus?, onSelect: (OrderStatus?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val dismissKeyboard = rememberKeyboardDismissal()
    Box {
        OutlinedButton(onClick = { dismissKeyboard(); expanded = true }) {
            Text("${selected?.label ?: "All Orders"} ▾")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("All Orders") }, onClick = { expanded = false; onSelect(null) })
            for (status in listOf(OrderStatus.IN_PROGRESS, OrderStatus.CLOSED, OrderStatus.INTERRUPTED)) {
                DropdownMenuItem(text = { Text(status.label) }, onClick = { expanded = false; onSelect(status) })
            }
        }
    }
}

@Composable
private fun OrderStatusBadge(status: OrderStatus) {
    val (icon, ink, background) = when (status) {
        OrderStatus.IN_PROGRESS -> Triple("▶︎", Color(0xFF185B31), Color(0xFFDEF2E3))
        OrderStatus.CLOSED -> Triple("✓", Color(0xFF424A49), Color(0xFFE9EDEC))
        OrderStatus.INTERRUPTED -> Triple("!", Color(0xFF735000), Color(0xFFFFE9B9))
        OrderStatus.UNAVAILABLE -> Triple("?", Color(0xFF424A49), Color(0xFFE9EDEC))
    }
    Surface(shape = RoundedCornerShape(12.dp), color = background, contentColor = ink) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(icon, Modifier.clearAndSetSemantics { }, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            Text(status.label, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun OrderSearch(
    query: String,
    onQueryChange: (String) -> Unit,
    recent: List<RecentOrder>,
    busy: Boolean,
    onScan: () -> Unit,
    onSubmit: (String) -> Unit,
    onSelect: (String) -> Unit
) {
    val dismissKeyboard = rememberKeyboardDismissal()
    var expanded by remember { mutableStateOf(false) }
    var anchorSize by remember { mutableStateOf(IntSize.Zero) }
    BoxWithConstraints(Modifier.fillMaxWidth().onSizeChanged { anchorSize = it }) {
        val searchField: @Composable (Modifier) -> Unit = { modifier ->
            OrderTextField(query, onQueryChange, label = { Text("Search order number") },
                enabled = !busy, singleLine = true, modifier = modifier,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                onSubmit = { if (!busy) { expanded = false; onSubmit(query) } })
        }
        val controls: @Composable () -> Unit = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = { dismissKeyboard(); expanded = true }, enabled = !busy,
                    modifier = Modifier.width(48.dp).semantics { contentDescription = "Recent orders" },
                    contentPadding = PaddingValues(0.dp)
                ) { Text("▼") }
                BarcodeScanButton(enabled = !busy, onClick = { dismissKeyboard(); onScan() })
            }
        }
        if (maxWidth < 340.dp || LocalDensity.current.fontScale > 1.2f) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.End) {
                searchField(Modifier.fillMaxWidth())
                controls()
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                searchField(Modifier.weight(1f))
                controls()
            }
        }
        if (expanded) {
            Popup(
                alignment = Alignment.TopEnd, offset = IntOffset(0, anchorSize.height),
                onDismissRequest = { expanded = false }, properties = PopupProperties(focusable = true)
            ) {
                val width = with(LocalDensity.current) { anchorSize.width.toDp() }
                Surface(Modifier.width(width), shape = MaterialTheme.shapes.medium, shadowElevation = 8.dp) {
                    if (recent.isEmpty()) {
                        Text("No orders available", Modifier.padding(16.dp))
                    } else {
                        LazyColumn(Modifier.heightIn(max = 340.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
                            items(recent, key = { it.key }) { order ->
                                Column(
                                    Modifier.fillMaxWidth().clickable(enabled = !busy) {
                                        expanded = false
                                        onSelect(order.orderNumber)
                                    }.padding(horizontal = 16.dp, vertical = 10.dp)
                                ) {
                                    Text(order.orderNumber, style = MaterialTheme.typography.titleMedium)
                                    Text("Last activity: ${displayDate(order.updatedAtUtc, order.timezoneId ?: ZoneId.systemDefault().id)}",
                                        style = MaterialTheme.typography.bodySmall)
                                    Text("Last action: ${order.latestAction?.let(::actionName) ?: "Unavailable"}",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BarcodeScanButton(enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.widthIn(min = 100.dp).height(72.dp),
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 12.dp)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Icon(painterResource(R.drawable.ic_barcode_scan), contentDescription = null, modifier = Modifier.size(32.dp))
            Text("SCAN")
        }
    }
}

@Composable
private fun OrderBarcodeScannerDialog(busy: Boolean, onBarcode: (String) -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column {
                Text("Scan order number", Modifier.padding(16.dp), style = MaterialTheme.typography.headlineSmall)
                CameraScreen(
                    scanning = true,
                    busy = busy,
                    onBarcode = { value -> onBarcode(value.trim()); onDismiss() },
                    onCancel = onDismiss,
                    singleBarcode = true,
                    barcodeSubject = "order number barcode"
                )
            }
        }
    }
}

@Composable
private fun CreateOrderDialog(
    state: AppUiState,
    onDismiss: () -> Unit,
    onCreate: (String, String) -> Unit,
    onOpenExisting: (String) -> Unit,
    onBarcodeAccepted: () -> Unit
) {
    var number by rememberSaveable { mutableStateOf("") }
    var note by rememberSaveable { mutableStateOf("") }
    var scanning by rememberSaveable { mutableStateOf(false) }
    if (scanning) {
        OrderBarcodeScannerDialog(state.busy, onBarcode = { value ->
            if (scanning) {
                scanning = false
                number = value
                onBarcodeAccepted()
            }
        }, onDismiss = { scanning = false })
        return
    }
    FormDialog(onDismissRequest = { if (!state.busy) onDismiss() }, title = { Text("New order") }, text = {
        val dismissKeyboard = rememberKeyboardDismissal()
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OrderTextField(
                        number, { number = it }, label = { Text("Order number") },
                        modifier = Modifier.weight(1f), enabled = !state.busy,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), singleLine = true
                    )
                    BarcodeScanButton(enabled = !state.busy, onClick = { dismissKeyboard(); scanning = true })
                }
                Text(
                    "Letters, numbers, hyphens and underscores; 1–64 characters.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OrderTextField(note, { note = it }, label = { Text("Initial note (optional)") }, minLines = 3, maxLines = 6)
            state.createOrderError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            state.existingOrderNumber?.let { existing ->
                TextButton(onClick = { onDismiss(); onOpenExisting(existing) }, enabled = !state.busy) { Text("Open $existing") }
            }
        }
    }, confirmButton = {
        val dismissKeyboard = rememberKeyboardDismissal()
        TextButton(enabled = !state.busy && number.isNotBlank(), onClick = { dismissKeyboard(); onCreate(number, note) }) { Text("Create order") }
    }, dismissButton = { TextButton(onClick = onDismiss, enabled = !state.busy) { Text("Cancel") } })
}

@Composable
private fun OrderScreen(state: AppUiState, actions: AppActions) {
    var addingNote by rememberSaveable { mutableStateOf(false) }
    var closing by rememberSaveable { mutableStateOf(false) }
    val dismissKeyboard = rememberKeyboardDismissal()
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) actions.importPhoto(uri)
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Working as ${state.username.orEmpty()}", style = MaterialTheme.typography.titleMedium)
            Text("Saved changes remain in the complete order history.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { actions.navigate(Screen.CAMERA) }, enabled = !state.busy, modifier = Modifier.weight(1f)) { Text("Add photo") }
                OutlinedButton(
                    onClick = { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    enabled = !state.busy, modifier = Modifier.weight(1f)
                ) { Text("Import photo") }
                OutlinedButton(onClick = { addingNote = true }, enabled = !state.busy, modifier = Modifier.weight(1f)) { Text("Add note") }
            }
        }
        item {
            Button(
                onClick = { dismissKeyboard(); closing = true },
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Close order session") }
        }
        if (state.photos.isNotEmpty()) item { PhotoQueueStatus(state, actions) }
        item { Text("Complete order history", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold) }
        items(state.orderEvents.asReversed(), key = { it.eventId }) { event ->
            val photo: (@Composable () -> Unit)? = if (event.photoFilename != null) {
                { OrderPhotoThumbnail(event.eventId, enabled = !state.busy, actions = actions) }
            } else null
            EventCard(event, includeOrder = false, photo = photo)
        }
        if (state.orderEvents.isEmpty()) item { InfoCard("No history available", "Refresh from the orders list to import synchronized order events.") }
        item { Spacer(Modifier.height(20.dp)) }
    }
    state.photoPreview?.let { bitmap ->
        AlertDialog(
            onDismissRequest = actions::dismissPhoto,
            title = { Text("Order photo") },
            text = {
                Image(bitmap.asImageBitmap(), contentDescription = "Order photo",
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp), contentScale = ContentScale.Fit)
            },
            confirmButton = { TextButton(onClick = actions::dismissPhoto) { Text("Done") } }
        )
    }
    if (addingNote) {
        var text by rememberSaveable { mutableStateOf("") }
        FormDialog(onDismissRequest = { addingNote = false }, title = { Text("Add note") }, text = {
            OrderTextField(text, { text = it }, label = { Text("Note") }, minLines = 4, maxLines = 9, modifier = Modifier.fillMaxWidth())
        }, confirmButton = {
            val dismissKeyboard = rememberKeyboardDismissal()
            TextButton(enabled = text.isNotBlank(), onClick = { dismissKeyboard(); addingNote = false; actions.addNote(text) }) { Text("Save note") } }, dismissButton = { TextButton(onClick = { addingNote = false }) { Text("Cancel") } })
    }
    if (closing) {
        CloseOrderDialog(
            orderNumber = state.orderNumber.orEmpty(),
            busy = state.busy,
            photosBlockingClose = state.photos.any { it.status in setOf(PhotoStatus.CAPTURING, PhotoStatus.QUEUED, PhotoStatus.SAVING, PhotoStatus.FAILED) },
            onDismiss = { closing = false },
            onClose = { cancel ->
                if (closing && !state.busy) {
                    closing = false
                    actions.closeOrder(cancel)
                }
            }
        )
    }
}

@Composable
private fun PhotoQueueStatus(state: AppUiState, actions: AppActions, thumbnails: Boolean = false) {
    val queued = state.photos.count { it.status == PhotoStatus.QUEUED || it.status == PhotoStatus.SAVING }
    val saved = state.photos.count { it.status == PhotoStatus.SAVED }
    val failed = state.photos.filter { it.status == PhotoStatus.FAILED }
    val interrupted = state.photos.filter { it.status == PhotoStatus.CAPTURE_FAILED }
    if (queued > 0 || saved > 0) {
        Text(listOfNotNull(
            if (queued == 1) "1 photo saving…" else if (queued > 1) "$queued photos saving…" else null,
            if (saved == 1) "1 photo saved" else if (saved > 1) "$saved photos saved" else null
        ).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
    }
    if (state.photos.any { it.reportPending }) {
        Text("Order report update pending", style = MaterialTheme.typography.bodySmall)
    }
    if (failed.isNotEmpty()) {
        val failureLabel = if (failed.size == 1) "1 photo failed to save." else "${failed.size} photos failed to save."
        Text("$failureLabel Check folder access and available space.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { actions.retryPhotos() }) { Text("Retry photos") }
    }
    if (interrupted.isNotEmpty()) {
        Text("A capture failed before reaching private storage. Retake the photo.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        if (failed.isEmpty()) TextButton(onClick = { actions.retryPhotos() }) { Text("Dismiss") }
    }
    if (thumbnails) {
        Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            state.photos.filter { it.status in setOf(PhotoStatus.QUEUED, PhotoStatus.SAVING, PhotoStatus.SAVED, PhotoStatus.FAILED) }
                .take(4).asReversed().forEach { job ->
                    key(job.id) {
                        val bitmap by produceState<android.graphics.Bitmap?>(null, job.id, job.status == PhotoStatus.SAVED) {
                            if (value == null) {
                                try { value = actions.loadStagedThumbnail(job) }
                                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                                catch (_: Exception) { /* The queue retains the photo state if a preview is unavailable. */ }
                            }
                        }
                        val label = when (job.status) {
                            PhotoStatus.QUEUED -> "Captured locally"
                            PhotoStatus.SAVING -> "Saving"
                            PhotoStatus.SAVED -> "Saved"
                            else -> "Failed"
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            bitmap?.let {
                                Image(it.asImageBitmap(), contentDescription = "$label photo", modifier = Modifier.size(48.dp),
                                    contentScale = ContentScale.Crop)
                            }
                            Text(label, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
        }
    }
}

@Composable
private fun CloseOrderDialog(
    orderNumber: String,
    busy: Boolean,
    photosBlockingClose: Boolean,
    onDismiss: () -> Unit,
    onClose: (cancel: Boolean) -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(decorFitsSystemWindows = true)
    ) {
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (photosBlockingClose) Text("Wait for photos to finish saving or retry failed photos before closing.")
                    Text("Close Order", style = MaterialTheme.typography.headlineSmall)
                    Text("Order number: $orderNumber", style = MaterialTheme.typography.titleSmall)
                    Text("Are you sure you want to close this order?", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Saved notes and photos will be preserved. You’ll remain logged in and can reopen this order later.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val actionSize = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                val actionShape = RoundedCornerShape(14.dp)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { onClose(false) }, enabled = !busy && !photosBlockingClose,
                        modifier = actionSize, shape = actionShape
                    ) { Text("Close Order") }
                    OutlinedButton(onClick = onDismiss, modifier = actionSize, shape = actionShape) {
                        Text("Cancel")
                    }
                    OutlinedButton(
                        onClick = { onClose(true) }, enabled = !busy && !photosBlockingClose,
                        modifier = actionSize, shape = actionShape,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) { Text("Mark session cancelled") }
                }
            }
        }
    }
}

@Composable
private fun AdminPinScreen(state: AppUiState, actions: AppActions) {
    val dismissKeyboard = rememberKeyboardDismissal()
    var pin by remember(state.adminConfigured) { mutableStateOf("") }
    var confirmation by remember(state.adminConfigured) { mutableStateOf("") }
    val valid = pin.matches(Regex("[0-9]{6,12}")) && (state.adminConfigured || pin == confirmation)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text(if (state.adminConfigured) "Administrator access" else "Protect this device", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        Text(if (state.adminConfigured) "Enter the administrator PIN to manage employees, device settings, and private activity history." else "Choose a 6–12 digit administrator PIN. This PIN belongs to this installation and is never placed in the shared orders folder.")
        Spacer(Modifier.height(24.dp))
        OrderTextField(pin, { pin = it.filter(Char::isDigit).take(12) }, label = { Text(if (state.adminConfigured) "Admin PIN" else "New admin PIN") }, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = if (state.adminConfigured) ImeAction.Done else ImeAction.Next), singleLine = true, modifier = Modifier.fillMaxWidth())
        if (!state.adminConfigured) {
            Spacer(Modifier.height(12.dp))
            OrderTextField(confirmation, { confirmation = it.filter(Char::isDigit).take(12) }, label = { Text("Confirm PIN") }, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        Spacer(Modifier.height(20.dp))
        Button(onClick = { dismissKeyboard(); actions.authenticateAdmin(pin); pin = ""; confirmation = "" }, enabled = valid && !state.busy, modifier = Modifier.fillMaxWidth()) { Text(if (state.adminConfigured) "Unlock admin panel" else "Create PIN") }
    }
}

@Composable
private fun AdminScreen(state: AppUiState, actions: AppActions) {
    val storagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) actions.setStorage(uri) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        DeviceCard(state)
        MenuCard("Manage Employees", "Register barcodes, edit names, and deactivate access", onClick = { actions.navigate(Screen.EMPLOYEES) })
        MenuCard("Device Activity Log", "Private history for this Android installation", onClick = { actions.navigate(Screen.ACTIVITY) })
        MenuCard("Diagnostics", "Storage, pending operations, and import information", onClick = { actions.navigate(Screen.DIAGNOSTICS) })
        MenuCard("Dataverse settings", "Microsoft account, environment, and employee lookup", onClick = { actions.navigate(Screen.DATAVERSE) })
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Orders folder", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(state.storageUri ?: "No production folder selected", style = MaterialTheme.typography.bodySmall)
                Text("Choose a local folder managed by your external synchronization software. OrderFlow does not connect to OneDrive.", style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = {
                    actions.beginStorageSelection()
                    storagePicker.launch(state.storageUri?.let(Uri::parse))
                }, enabled = !state.busy) { Text("Choose storage directory") }
            }
        }
        ElevatedCard(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(state.developerMode, { actions.setDeveloperMode(it) }, enabled = !state.busy)
                Column(Modifier.weight(1f)) {
                    Text("Developer Mode", style = MaterialTheme.typography.titleMedium)
                    Text("Test User · TEST-USER-001\nTest orders and logs stay private.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        ElevatedCard(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().toggleable(
                value = state.soundEffectsEnabled,
                enabled = !state.busy,
                role = Role.Switch,
                onValueChange = actions::setSoundEffectsEnabled
            ).padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("Sound Effects", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(checked = state.soundEffectsEnabled, onCheckedChange = null, enabled = !state.busy)
            }
        }
        OutlinedButton(onClick = actions::logoutAdmin, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("Lock admin panel") }
    }
}

@Composable
private fun EmployeesScreen(state: AppUiState, actions: AppActions) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Button(onClick = { actions.editEmployee() }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("Add employee") }
        }
        if (state.employees.isEmpty()) item { InfoCard("Register your team", "Each employee needs a unique barcode. Inactive employees cannot sign in.") }
        items(state.employees, key = { it.id }) { employee ->
            ElevatedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(employee.username, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(employee.barcode, style = MaterialTheme.typography.bodySmall)
                        Text(if (employee.isDeveloper) "Developer test employee" else if (employee.active) "Active" else "Deactivated", color = if (employee.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
                    }
                    if (!employee.isDeveloper) TextButton(onClick = { actions.editEmployee(employee.id) }, enabled = !state.busy) { Text("Edit") }
                }
            }
        }
    }
}

@Composable
private fun EmployeeEditor(state: AppUiState, actions: AppActions) {
    val dismissKeyboard = rememberKeyboardDismissal()
    val draft = state.employeeDraft ?: return
    val barcodeError = state.employeeBarcodeError
    val enabled = !state.busy
    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OrderTextField(
            draft.username, { name -> actions.updateEmployeeDraft { it.copy(username = name) } },
            label = { Text("Username") }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OrderTextField(
                draft.barcode, { barcode -> actions.updateEmployeeDraft { it.copy(barcode = barcode) } },
                label = { Text("Employee barcode") }, singleLine = true, enabled = enabled,
                isError = barcodeError != null, modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = { dismissKeyboard(); actions.scanEmployeeBarcode() }, enabled = enabled) {
                Text("Scan Barcode")
            }
        }
        barcodeError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(draft.active, { active -> actions.updateEmployeeDraft { it.copy(active = active) } }, enabled = enabled)
            Text("Employee is active")
        }
        Button(
            onClick = { dismissKeyboard(); actions.saveEmployee() },
            enabled = enabled && draft.username.isNotBlank() && draft.barcode.isNotBlank() && barcodeError == null,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Save employee") }
        TextButton(onClick = actions::back, enabled = enabled, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text("Cancel")
        }
    }
}

@Composable
private fun ActivityScreen(state: AppUiState, actions: AppActions) {
    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown"), actions::exportActivity)
    var filtersExpanded by rememberSaveable { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { DeviceCard(state) }
        item {
            InfoCard(if (state.activityFilter.developer) "Developer test history" else "Protected device history", "This history is stored privately on this device. Export only when you intend to create a copy outside protected storage.")
        }
        item {
            Button(onClick = { actions.beginExport()?.let { exportPicker.launch(it) } }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("Export Device Activity Log") }
        }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { filtersExpanded = !filtersExpanded }, modifier = Modifier.weight(1f)) { Text(if (filtersExpanded) "Hide filters" else "Search and filters") }
                TextButton(onClick = { actions.filterActivity(state.activityFilter.copy(oldestFirst = !state.activityFilter.oldestFirst)) }) { Text(if (state.activityFilter.oldestFirst) "Oldest first ↑" else "Newest first ↓") }
            }
        }
        if (filtersExpanded) item { ActivityFilters(state.activityFilter, actions::filterActivity) }
        if (state.activity.isEmpty()) item { InfoCard("No matching activity", "Adjust the filters, or complete an action to add activity to this device's history.") }
        items(state.activity, key = { it.eventId }) { event -> EventCard(event, includeOrder = true) }
        if (state.moreActivity) item { OutlinedButton(onClick = actions::loadMoreActivity, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("Load more activity") } }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun ActivityFilters(filter: ActivityFilter, onApply: (ActivityFilter) -> Unit) {
    val dismissKeyboard = rememberKeyboardDismissal()
    var draft by remember(filter) { mutableStateOf(filter) }
    var actionsOpen by remember { mutableStateOf(false) }
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OrderTextField(draft.search, { draft = draft.copy(search = it) }, label = { Text("Search activity") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OrderTextField(draft.fromDate, { draft = draft.copy(fromDate = it) }, label = { Text("From YYYY-MM-DD") }, singleLine = true, modifier = Modifier.weight(1f))
                OrderTextField(draft.toDate, { draft = draft.copy(toDate = it) }, label = { Text("To YYYY-MM-DD") }, singleLine = true, modifier = Modifier.weight(1f))
            }
            OrderTextField(draft.username, { draft = draft.copy(username = it) }, label = { Text("Employee username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OrderTextField(draft.orderNumber, { draft = draft.copy(orderNumber = it) }, label = { Text("Order number") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Box {
                OutlinedButton(onClick = { dismissKeyboard(); actionsOpen = true }) { Text(if (draft.eventType.isBlank()) "Action: All" else actionName(draft.eventType)) }
                DropdownMenu(expanded = actionsOpen, onDismissRequest = { actionsOpen = false }, modifier = Modifier.heightIn(max = 320.dp)) {
                    DropdownMenuItem(text = { Text("All actions") }, onClick = { draft = draft.copy(eventType = ""); actionsOpen = false })
                    EventType.entries.forEach { type -> DropdownMenuItem(text = { Text(actionName(type.name)) }, onClick = { draft = draft.copy(eventType = type.name); actionsOpen = false }) }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(draft.developer, { draft = draft.copy(developer = it) })
                Text("View developer test activity")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { dismissKeyboard(); onApply(draft) }, modifier = Modifier.weight(1f)) { Text("Apply filters") }
                TextButton(onClick = { onApply(ActivityFilter(developer = draft.developer)) }) { Text("Reset") }
            }
        }
    }
}

@Composable
private fun OrderPhotoThumbnail(eventId: String, enabled: Boolean, actions: AppActions) {
    val size = 96.dp
    val maxEdge = with(LocalDensity.current) { size.roundToPx().coerceIn(1, 512) }
    var retry by remember(eventId) { mutableIntStateOf(0) }
    val thumbnail by produceState<Result<Bitmap>?>(null, eventId, maxEdge, retry) {
        value = null
        value = try {
            Result.success(actions.loadPhotoThumbnail(eventId, maxEdge))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
    val result = thumbnail
    val bitmap = result?.getOrNull()
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "Order photo thumbnail",
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(size)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable(enabled = enabled, role = Role.Button, onClickLabel = "View photo") {
                    actions.viewPhoto(eventId)
                }
        )
    } else if (result == null) {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(24.dp))
        }
    } else {
        Text("Photo unavailable", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { retry++ }, enabled = enabled) { Text("Retry photo") }
    }
}

@Composable
private fun EventCard(event: ActivityEvent, includeOrder: Boolean, photo: (@Composable () -> Unit)? = null) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(actionName(event.eventType), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text("${event.username ?: "Unknown employee"} · ${displayDate(event.timestampUtc, event.timezoneId)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (includeOrder) event.orderNumber?.let { Text("Order: $it", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
            val filename = event.photoFilename
            event.details?.takeIf { detail ->
                detail.isNotBlank() && (photo == null ||
                    (detail != "Photo: $filename" && detail != "Photo: ${filename?.substringAfterLast('/')}"))
            }?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (photo != null) photo()
            else filename?.let { Text("Photo: $it", style = MaterialTheme.typography.bodySmall) }
            if (event.detectedAtUtc != null && event.detectedAtUtc != event.timestampUtc) Text("Detected: ${displayDate(event.detectedAtUtc, event.timezoneId)}", style = MaterialTheme.typography.bodySmall)
            Text(event.deviceModel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (event.isDeveloperEvent) Text("TEST ACTIVITY", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
        }
    }
}

@Composable
private fun DiagnosticsScreen(state: AppUiState) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { DeviceCard(state) }
        item { InfoCard("Storage", state.storageUri ?: "Production orders folder not configured") }
        if (state.diagnostics.isEmpty()) item { InfoCard("No diagnostics", "No storage or import issues have been reported.") }
        items(state.diagnostics) { message -> InfoCard("Status", message) }
    }
}

@Composable
private fun DeviceCard(state: AppUiState) {
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(state.deviceModel, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text("Device ID: ${state.deviceId}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun InfoCard(title: String, body: String) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(body, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun MenuCard(title: String, subtitle: String, onClick: () -> Unit) {
    ElevatedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("→", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}

private fun actionName(type: String): String = when (type) {
    "EMPLOYEE_LOGIN" -> "Employee login"
    "EMPLOYEE_LOGOUT" -> "Employee logout"
    "SESSION_EXPIRED_MIDNIGHT" -> "Session expired at midnight"
    "ORDER_CREATED" -> "Order created"
    "ORDER_OPENED" -> "Order opened"
    "ORDER_SESSION_CLOSED" -> "Order session closed"
    "ORDER_SESSION_CANCELLED" -> "Order session interrupted / cancelled"
    "PHOTO_ADDED" -> "Photo added"
    "NOTE_ADDED" -> "Note added"
    "ADMIN_LOGIN" -> "Administrator login"
    "ADMIN_LOGOUT" -> "Administrator logout"
    "EMPLOYEE_REGISTERED" -> "Employee registered"
    "EMPLOYEE_UPDATED" -> "Employee updated"
    "EMPLOYEE_DEACTIVATED" -> "Employee deactivated"
    "STORAGE_CONFIGURED" -> "Orders folder configured"
    "DEVELOPER_MODE_CHANGED" -> "Developer Mode changed"
    else -> type.replace('_', ' ').lowercase().replaceFirstChar(Char::uppercase)
}

private fun displayDate(timestamp: Long, timezone: String = ZoneId.systemDefault().id): String = runCatching {
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").format(Instant.ofEpochMilli(timestamp).atZone(ZoneId.of(timezone)))
}.getOrElse { formatTimestamp(timestamp, "UTC") }
