package com.thexcoder.orderflow.dataverse

import com.google.zxing.BarcodeFormat
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal data class DataverseConfigDraft(
    val tenantId: String = "",
    val clientId: String = "",
    val environmentUrl: String = ""
) {
    constructor(config: DataverseConfig) : this(config.tenantId, config.clientId, config.environmentUrl)

    fun validate() = DataverseConfig.parse(tenantId, clientId, environmentUrl)
}

internal enum class DataverseScanTarget(val label: String) {
    TENANT("Tenant ID"),
    CLIENT("Application (Client) ID"),
    ENVIRONMENT("Dataverse Environment URL"),
    FULL("full configuration");

    fun apply(draft: DataverseConfigDraft, value: String): DataverseConfigDraft = when (this) {
        TENANT -> draft.copy(tenantId = DataverseConfig.parseTenantId(value))
        CLIENT -> draft.copy(clientId = DataverseConfig.parseClientId(value))
        ENVIRONMENT -> draft.copy(environmentUrl = DataverseConfig.parseEnvironmentUrl(value))
        FULL -> DataverseConfigDraft(DataverseProvisioning.decode(value))
    }
}

internal object DataverseProvisioning {
    private const val TYPE = "orderflow-dataverse"
    private const val VERSION = 1
    private val fields = setOf("type", "version", "tenantId", "clientId", "environmentUrl")

    fun decode(payload: String): DataverseConfig {
        require(payload.length <= 4096) { "The configuration QR code is too large." }
        val json = runCatching { Json.parseToJsonElement(payload) }.getOrNull() as? JsonObject
        require(json != null && json.string("type") == TYPE) { "Scan an OrderFlow Dataverse configuration QR code." }
        val version = json["version"] as? JsonPrimitive
        require(version != null && !version.isString && version.intOrNull != null) {
            "The configuration QR code must specify an integer version."
        }
        require(version == JsonPrimitive(VERSION)) { "This configuration QR code version is unsupported." }
        require(json.keys == fields) { "The configuration QR code must contain only the required configuration fields." }
        return DataverseConfig.parse(
            requireNotNull(json.string("tenantId")) { "The configuration QR code must contain a Tenant ID string." },
            requireNotNull(json.string("clientId")) { "The configuration QR code must contain a Client ID string." },
            requireNotNull(json.string("environmentUrl")) { "The configuration QR code must contain an environment URL string." }
        )
    }

    fun qrCode(config: DataverseConfig): BitMatrix {
        val payload = buildJsonObject {
            put("type", TYPE)
            put("version", VERSION)
            put("tenantId", config.tenantId)
            put("clientId", config.clientId)
            put("environmentUrl", config.environmentUrl)
        }
        return QRCodeWriter().encode(payload.toString(), BarcodeFormat.QR_CODE, 0, 0)
    }

    private fun JsonObject.string(key: String) =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}
