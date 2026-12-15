package com.thexcoder.orderflow

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the bundled ML Kit model on a real bitmap, rather than mocking barcode recognition. */
@RunWith(AndroidJUnit4::class)
class OfflineBarcodeTest {
    @Test fun bundledModelDecodesTestEmployeeBarcodeWithoutInternetPermission() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        assertEquals(
            "The installed app must not require network access for barcode scanning",
            PackageManager.PERMISSION_DENIED,
            target.packageManager.checkPermission(Manifest.permission.INTERNET, target.packageName)
        )
        assertDecodes("test-user-001-qr.png", "TEST-USER-001", Barcode.FORMAT_QR_CODE)
    }

    @Test fun bundledModelDecodesCode128() =
        assertDecodes("employee-code-128.png", "EMP-C128", Barcode.FORMAT_CODE_128)

    @Test fun bundledModelDecodesCode39() =
        assertDecodes("employee-code-39.png", "EMP-C39", Barcode.FORMAT_CODE_39)

    private fun assertDecodes(fixture: String, value: String, format: Int) {
        val bitmap = InstrumentationRegistry.getInstrumentation().context.assets.open(fixture).use {
            requireNotNull(BitmapFactory.decodeStream(it)) { "Invalid barcode fixture $fixture" }
        }
        val scanner = BarcodeScanning.getClient()
        try {
            val results = Tasks.await(scanner.process(InputImage.fromBitmap(bitmap, 0)), 30, TimeUnit.SECONDS)
            assertTrue("Bundled model did not recognize $fixture", results.any {
                it.rawValue == value && it.format == format
            })
        } finally {
            scanner.close()
            bitmap.recycle()
        }
    }
}
