package com.thexcoder.orderflow.dataverse

import java.net.URI
import java.util.Locale
import java.util.UUID

class DataverseConfig private constructor(
    val tenantId: String,
    val clientId: String,
    val environmentUrl: String
) {
    val authority = "https://login.microsoftonline.com/$tenantId"
    val scope = environmentUrl.replace(".api.crm", ".crm") + "/user_impersonation"

    override fun equals(other: Any?) = other is DataverseConfig &&
        tenantId == other.tenantId && clientId == other.clientId && environmentUrl == other.environmentUrl

    override fun hashCode() = listOf(tenantId, clientId, environmentUrl).hashCode()

    companion object {
        const val SYSTEM_ACCOUNT = "orderflow@wundagroup.com"
        const val REDIRECT_URI = "msauth://com.thexcoder.orderflow/4WlfnKt26au3K0TH4L11FMq2T1M%3D"
        private val guid = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
        private val organizationHost = Regex(
            "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.(?:api\\.)?" +
                "crm(?:2|3|4|5|6|7|8|9|11|12|14|15|16|17|19|20|21|22)?\\.dynamics\\.com"
        )

        internal fun isGuid(value: String) = guid.matches(value) &&
            UUID.fromString(value) != UUID(0, 0)

        fun parse(tenant: String, client: String, environment: String) = DataverseConfig(
            parseTenantId(tenant), parseClientId(client), parseEnvironmentUrl(environment)
        )

        internal fun parseTenantId(value: String) = parseId(value, "Tenant ID")

        internal fun parseClientId(value: String) = parseId(value, "Application (Client) ID")

        private fun parseId(value: String, label: String): String {
            val id = value.trim()
            require(isGuid(id)) { "Enter a valid Microsoft Entra $label (UUID)." }
            return id.lowercase(Locale.ROOT)
        }

        internal fun parseEnvironmentUrl(environment: String): String {
            val uri = runCatching { URI(environment.trim()) }.getOrNull()
            val host = uri?.host?.lowercase(Locale.ROOT)
            require(
                uri != null && host != null && organizationHost.matches(host) &&
                    uri.scheme.equals("https", ignoreCase = true) &&
                    uri.rawAuthority.equals(uri.host, ignoreCase = true) &&
                    uri.rawQuery == null && uri.rawFragment == null &&
                    uri.rawPath in setOf("", "/")
            ) { "Enter the HTTPS Dataverse organization URL, such as https://yourorg.crm11.dynamics.com." }
            return "https://$host"
        }
    }
}
