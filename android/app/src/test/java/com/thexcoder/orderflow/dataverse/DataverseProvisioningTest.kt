package com.thexcoder.orderflow.dataverse

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DataverseProvisioningTest {
    private val original = DataverseConfigDraft("existing tenant", "existing client", "existing URL")
    private val payload = """
        {
          "type": "orderflow-dataverse",
          "version": 1,
          "tenantId": "$TENANT",
          "clientId": "$CLIENT",
          "environmentUrl": "$ENVIRONMENT"
        }
    """.trimIndent()

    @Test fun fullConfigurationValidatesAndPopulatesAllFields() {
        val scanned = DataverseScanTarget.FULL.apply(original, payload)
        assertEquals(DataverseConfigDraft(TENANT, CLIENT, ENVIRONMENT), scanned)
        assertEquals(DataverseConfig.parse(TENANT, CLIENT, ENVIRONMENT), scanned.validate())
    }

    @Test fun individualScansReplaceOnlyTheirSelectedField() {
        assertEquals(original.copy(tenantId = TENANT),
            DataverseScanTarget.TENANT.apply(original, " ${TENANT.uppercase()} "))
        assertEquals(original.copy(clientId = CLIENT),
            DataverseScanTarget.CLIENT.apply(original, " ${CLIENT.uppercase()} "))
        assertEquals(original.copy(environmentUrl = ENVIRONMENT),
            DataverseScanTarget.ENVIRONMENT.apply(original, " HTTPS://WORK.crm11.dynamics.com/ "))
    }

    @Test fun fieldScanningRejectsMismatchedAndInvalidValues() {
        val invalid = listOf(
            DataverseScanTarget.TENANT to ENVIRONMENT,
            DataverseScanTarget.TENANT to "00000000-0000-0000-0000-000000000000",
            DataverseScanTarget.CLIENT to "00000000-1111-2222",
            DataverseScanTarget.CLIENT to payload,
            DataverseScanTarget.ENVIRONMENT to TENANT
        )
        for ((target, value) in invalid) {
            assertThrows(IllegalArgumentException::class.java) { target.apply(original, value) }
        }
        assertEquals(DataverseConfigDraft("existing tenant", "existing client", "existing URL"), original)
    }

    @Test fun malformedOrUntrustedUrlsAreRejectedInBothScanModes() {
        val urls = listOf(
            "http://work.crm11.dynamics.com",
            "https://work.crm11.dynamics.com.example.org",
            "https://user@work.crm11.dynamics.com",
            "https://work.crm11.dynamics.com:8443",
            "https://work.crm11.dynamics.com/api/data/v9.2",
            "https://work.crm11.dynamics.com/#fragment",
            "https://work.crm11.dynamics.com/?query=1",
            "https://"
        )
        for (url in urls) {
            assertThrows(url, IllegalArgumentException::class.java) {
                DataverseScanTarget.ENVIRONMENT.apply(original, url)
            }
            assertThrows(url, IllegalArgumentException::class.java) {
                DataverseScanTarget.FULL.apply(original, payload.replace(ENVIRONMENT, url))
            }
        }
    }

    @Test fun malformedWrongTypeAndIncompleteQrPayloadsAreRejected() {
        val invalid = listOf(
            "{", "[]", "1111", payload.replace("orderflow-dataverse", "different-app"),
            payload.replace(""""tenantId": "$TENANT",""", ""),
            payload.replace(""""$CLIENT"""", "null"),
            payload.replace(""""$TENANT"""", "1234"),
            payload.replace(CLIENT, "invalid-client-id"),
            payload.replace(""""environmentUrl":""", """"url":"""),
            payload.replace(""""type":""", """"clientSecret": "fake-secret", "type":""")
        )
        for (json in invalid) {
            assertThrows(IllegalArgumentException::class.java) { DataverseProvisioning.decode(json) }
        }
    }

    @Test fun numericUnsupportedVersionsReceiveAnExplicitValidationError() {
        for (version in listOf("0", "2", "-1")) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                DataverseProvisioning.decode(payload.replace(""""version": 1""", """"version": $version"""))
            }
            assertTrue(error.message.orEmpty().contains("unsupported"))
        }
        for (invalidVersion in listOf("null", "1.0", "\"1\"")) {
            assertThrows(IllegalArgumentException::class.java) {
                DataverseProvisioning.decode(payload.replace(""""version": 1""", """"version": $invalidVersion"""))
            }
        }
    }

    @Test fun generatedQrContainsOnlyTheVersionedPublicConfiguration() {
        val config = DataverseConfig.parse(TENANT, CLIENT, ENVIRONMENT)
        val matrix = DataverseProvisioning.qrCode(config)
        val pixels = IntArray(matrix.width * matrix.height) { index ->
            if (matrix[index % matrix.width, index / matrix.width]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(matrix.width, matrix.height, pixels)))
        val text = QRCodeReader().decode(bitmap, mapOf(DecodeHintType.PURE_BARCODE to true)).text
        val json = Json.parseToJsonElement(text) as JsonObject
        assertEquals(setOf("type", "version", "tenantId", "clientId", "environmentUrl"), json.keys)
        assertEquals(config, DataverseProvisioning.decode(text))
    }
}
