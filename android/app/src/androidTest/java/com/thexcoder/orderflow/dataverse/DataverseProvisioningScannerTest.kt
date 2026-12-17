package com.thexcoder.orderflow.dataverse

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.zxing.BarcodeFormat
import com.google.zxing.common.BitMatrix
import com.google.zxing.oned.Code128Writer
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DataverseProvisioningScannerTest {
    @Test fun bundledScannerReadsGeneratedConfigurationQrCode() {
        val config = DataverseConfig.parse(
            "aaaaaaaa-1111-2222-3333-444444444444",
            "bbbbbbbb-1111-2222-3333-444444444444",
            "https://example.crm11.dynamics.com"
        )
        val payload = scan(DataverseProvisioning.qrCode(config), Barcode.FORMAT_QR_CODE)
        assertEquals(DataverseConfigDraft(config), DataverseScanTarget.FULL.apply(DataverseConfigDraft(), payload))
    }

    @Test fun bundledScannerReadsCode128UuidIntoSelectedField() {
        val id = "aaaaaaaa-1111-2222-3333-444444444444"
        val matrix = Code128Writer().encode(id, BarcodeFormat.CODE_128, 960, 150)
        val payload = scan(matrix, Barcode.FORMAT_CODE_128)
        val draft = DataverseConfigDraft(tenantId = "current tenant", environmentUrl = "current URL")
        assertEquals(draft.copy(clientId = id), DataverseScanTarget.CLIENT.apply(draft, payload))
    }

    private fun scan(matrix: BitMatrix, format: Int): String {
        val pixels = IntArray(matrix.width * matrix.height) { index ->
            if (matrix[index % matrix.width, index / matrix.width]) Color.BLACK else Color.WHITE
        }
        val bitmap = Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
        val frame = if (format == Barcode.FORMAT_QR_CODE) {
            Bitmap.createScaledBitmap(bitmap, matrix.width * 8, matrix.height * 8, false)
        } else bitmap
        val scanner = BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(format).build())
        try {
            val results = Tasks.await(scanner.process(InputImage.fromBitmap(frame, 0)), 30, TimeUnit.SECONDS)
            return requireNotNull(results.single { it.format == format }.rawValue)
        } finally {
            scanner.close()
            if (frame !== bitmap) frame.recycle()
            bitmap.recycle()
        }
    }
}
