package com.thexcoder.orderflow.ui

import android.app.Activity
import android.graphics.Bitmap
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.mlkit.vision.barcode.common.Barcode
import com.thexcoder.orderflow.dataverse.DataverseConfig
import com.thexcoder.orderflow.dataverse.DataverseConfigDraft
import com.thexcoder.orderflow.dataverse.DataverseProvisioning
import com.thexcoder.orderflow.dataverse.DataverseScanTarget
import com.thexcoder.orderflow.dataverse.DataverseSettingsState
import kotlinx.coroutines.flow.StateFlow

interface DataverseActions {
    val dataverseState: StateFlow<DataverseSettingsState>
    fun canUseDataverse(): Boolean
    fun refreshDataverse()
    fun saveDataverse(tenant: String, client: String, environment: String)
    fun signInMicrosoft(activity: Activity)
    fun signOutMicrosoft()
    fun testDataverseConnection()
    fun testDataverseEmployee(number: String)
    fun clearDataverseDiagnostics()
}

private val draftSaver = listSaver<DataverseConfigDraft, String>(
    save = { listOf(it.tenantId, it.clientId, it.environmentUrl) },
    restore = { DataverseConfigDraft(it[0], it[1], it[2]) }
)

@Composable
internal fun DataverseScreen(actions: DataverseActions) {
    val state by actions.dataverseState.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    val dismissKeyboard = rememberKeyboardDismissal()
    val config = state.config
    var draft by rememberSaveable(config, stateSaver = draftSaver) {
        mutableStateOf(config?.let(::DataverseConfigDraft) ?: DataverseConfigDraft())
    }
    var scanTarget by remember { mutableStateOf<DataverseScanTarget?>(null) }
    var scanError by remember { mutableStateOf<Pair<DataverseScanTarget, String>?>(null) }
    var hasScannedValues by rememberSaveable(config) { mutableStateOf(false) }
    var confirmSave by remember { mutableStateOf(false) }
    var showQr by remember { mutableStateOf(false) }
    var formError by remember { mutableStateOf<String?>(null) }
    var employee by remember { mutableStateOf("1111") }
    val validated = remember(draft) { runCatching { draft.validate() } }
    val saved = config != null && validated.getOrNull() == config
    val ready = saved && !state.busy

    fun openScanner(target: DataverseScanTarget) {
        if (state.busy || !actions.canUseDataverse()) return
        dismissKeyboard()
        scanTarget = target
    }

    fun updateDraft(newDraft: DataverseConfigDraft, target: DataverseScanTarget) {
        draft = newDraft
        formError = null
        if (scanError?.first == target) scanError = null
    }

    fun saveConfiguration() {
        if (!state.busy && actions.canUseDataverse()) {
            actions.saveDataverse(draft.tenantId, draft.clientId, draft.environmentUrl)
        }
    }

    LaunchedEffect(actions) { actions.refreshDataverse() }

    scanTarget?.let { target ->
        DataverseScannerDialog(target, onDismiss = { scanTarget = null }, onBarcode = { value ->
            if (scanTarget == target && actions.canUseDataverse()) {
                scanTarget = null
                try {
                    draft = target.apply(draft, value)
                    hasScannedValues = true
                    scanError = null
                    formError = null
                } catch (error: IllegalArgumentException) {
                    scanError = target to (error.message ?: "This code could not be used for configuration.")
                }
            }
        })
    }

    val reviewed = validated.getOrNull()
    if (confirmSave && reviewed != null) {
        AlertDialog(
            onDismissRequest = { confirmSave = false },
            title = { Text("Save scanned configuration?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Check these values against your Microsoft Entra and Dataverse settings before saving.")
                    Text("Tenant ID\n${reviewed.tenantId}")
                    Text("Application (Client) ID\n${reviewed.clientId}")
                    Text("Dataverse Environment URL\n${reviewed.environmentUrl}")
                }
            },
            confirmButton = {
                Button(onClick = { confirmSave = false; saveConfiguration() }) { Text("Confirm and save") }
            },
            dismissButton = { TextButton(onClick = { confirmSave = false }) { Text("Cancel") } }
        )
    }
    if (showQr && config != null) ConfigurationQrDialog(config, onDismiss = { showQr = false })

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        ScannableDataverseField(DataverseScanTarget.TENANT, draft.tenantId, !state.busy, scanError,
            onValueChange = { updateDraft(draft.copy(tenantId = it), DataverseScanTarget.TENANT) }, onScan = ::openScanner)
        ScannableDataverseField(DataverseScanTarget.CLIENT, draft.clientId, !state.busy, scanError,
            onValueChange = { updateDraft(draft.copy(clientId = it), DataverseScanTarget.CLIENT) }, onScan = ::openScanner)
        ScannableDataverseField(DataverseScanTarget.ENVIRONMENT, draft.environmentUrl, !state.busy, scanError,
            onValueChange = { updateDraft(draft.copy(environmentUrl = it), DataverseScanTarget.ENVIRONMENT) }, onScan = ::openScanner)
        OutlinedButton(
            onClick = { openScanner(DataverseScanTarget.FULL) }, enabled = !state.busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
        ) { Text("Scan Full Configuration") }
        scanError?.takeIf { it.first == DataverseScanTarget.FULL }?.let {
            Text(it.second, color = MaterialTheme.colorScheme.error)
        }
        Button(
            onClick = {
                dismissKeyboard()
                val validationError = validated.exceptionOrNull()
                formError = validationError?.message
                if (validationError == null) {
                    if (hasScannedValues) confirmSave = true else saveConfiguration()
                }
            },
            enabled = !state.busy, modifier = Modifier.fillMaxWidth()
        ) { Text("Save configuration") }
        formError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        OutlinedButton(
            onClick = { if (actions.canUseDataverse()) { dismissKeyboard(); showQr = true } },
            enabled = config != null && !state.busy, modifier = Modifier.fillMaxWidth()
        ) { Text("Show Configuration QR Code") }
        Text("Connected account\n${state.account ?: "None"}")
        Text("Authentication status\n${state.status}")
        Button(
            onClick = { dismissKeyboard(); activity?.let(actions::signInMicrosoft) },
            enabled = ready && activity != null, modifier = Modifier.fillMaxWidth()
        ) { Text("Microsoft Sign In") }
        OutlinedButton(
            onClick = actions::signOutMicrosoft,
            enabled = config != null && !state.busy, modifier = Modifier.fillMaxWidth()
        ) { Text("Microsoft Sign Out") }
        OutlinedButton(
            onClick = actions::testDataverseConnection,
            enabled = ready && state.account != null, modifier = Modifier.fillMaxWidth()
        ) { Text("Test connection") }
        OrderTextField(employee, { employee = it }, label = { Text("Employee Number") },
            enabled = !state.busy, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedButton(
            onClick = { dismissKeyboard(); actions.testDataverseEmployee(employee) },
            enabled = ready && state.account != null && employee.isNotBlank(), modifier = Modifier.fillMaxWidth()
        ) { Text("Test employee lookup") }
        Text("Diagnostics", style = MaterialTheme.typography.titleMedium)
        state.diagnostics.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        OutlinedButton(
            onClick = actions::clearDataverseDiagnostics,
            enabled = !state.busy && state.diagnostics.isNotEmpty(), modifier = Modifier.fillMaxWidth()
        ) { Text("Clear diagnostics") }
    }
}

@Composable
private fun ScannableDataverseField(
    target: DataverseScanTarget,
    value: String,
    enabled: Boolean,
    scanError: Pair<DataverseScanTarget, String>?,
    onValueChange: (String) -> Unit,
    onScan: (DataverseScanTarget) -> Unit
) {
    val error = scanError?.takeIf { it.first == target }?.second
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
        OrderTextField(value, onValueChange, label = { Text(target.label) }, enabled = enabled,
            singleLine = true, modifier = Modifier.weight(1f), isError = error != null,
            supportingText = error?.let { { Text(it) } })
        BarcodeScanButton(enabled, Modifier.semantics { contentDescription = "Scan ${target.label}" }) { onScan(target) }
    }
}

@Composable
private fun DataverseScannerDialog(target: DataverseScanTarget, onDismiss: () -> Unit, onBarcode: (String) -> Unit) {
    val full = target == DataverseScanTarget.FULL
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column {
                Text("Scan ${target.label}", Modifier.padding(16.dp), style = MaterialTheme.typography.headlineSmall)
                CameraScreen(
                    scanning = true,
                    busy = false,
                    onBarcode = onBarcode,
                    onCancel = onDismiss,
                    singleBarcode = true,
                    barcodeSubject = if (full) "OrderFlow configuration QR code" else "QR code or Code 128 barcode",
                    barcodeFormats = if (full) listOf(Barcode.FORMAT_QR_CODE)
                    else listOf(Barcode.FORMAT_QR_CODE, Barcode.FORMAT_CODE_128)
                )
            }
        }
    }
}

@Composable
private fun ConfigurationQrDialog(config: DataverseConfig, onDismiss: () -> Unit) {
    val bitmap = remember(config) {
        val matrix = DataverseProvisioning.qrCode(config)
        val pixels = IntArray(matrix.width * matrix.height) { index ->
            if (matrix[index % matrix.width, index / matrix.width]) android.graphics.Color.BLACK
            else android.graphics.Color.WHITE
        }
        Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Configuration QR code") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("On the other device, open Dataverse settings and select Scan Full Configuration to copy these saved settings.")
                Image(bitmap, contentDescription = "QR code for the saved Dataverse configuration",
                    modifier = Modifier.widthIn(max = 290.dp).fillMaxWidth().aspectRatio(1f),
                    filterQuality = FilterQuality.None)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}
