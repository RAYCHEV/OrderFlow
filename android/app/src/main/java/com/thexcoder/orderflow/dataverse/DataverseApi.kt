package com.thexcoder.orderflow.dataverse

import java.io.IOException
import java.io.ByteArrayOutputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal open class DataverseFailure(message: String) : Exception(message)

internal data class DataverseHttpResponse(
    val status: Int,
    val body: String = "",
    val retryAfter: String? = null,
    val authenticate: String? = null
)

internal fun interface DataverseTransport {
    suspend fun get(uri: URI, token: String): DataverseHttpResponse
}

internal object HttpsDataverseTransport : DataverseTransport {
    override suspend fun get(uri: URI, token: String): DataverseHttpResponse = withContext(Dispatchers.IO) {
        val connection = uri.toURL().openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = "GET"
            connection.connectTimeout = 12_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("OData-Version", "4.0")
            connection.setRequestProperty("OData-MaxVersion", "4.0")
            val status = connection.responseCode
            val body = if (status in 200..299) {
                connection.inputStream.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > 128 * 1024) throw invalidResponse()
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray().toString(Charsets.UTF_8)
                }
            } else ""
            DataverseHttpResponse(status, body, connection.getHeaderField("Retry-After"),
                connection.getHeaderField("WWW-Authenticate"))
        } finally {
            connection.disconnect()
        }
    }
}

internal sealed interface EmployeeLookup {
    data object Unknown : EmployeeLookup
    data class Found(val id: String, val name: String, val number: String, val state: Int, val status: Int) :
        EmployeeLookup {
        val eligible: Boolean get() = state == 0
    }
}

internal class DataverseApi(
    private val config: DataverseConfig,
    private val transport: DataverseTransport = HttpsDataverseTransport
) {
    private var employeeEntitySet: String? = null

    suspend fun testConnection(token: String): String {
        val identity = get("WhoAmI", token)
        if (!listOf("UserId", "BusinessUnitId", "OrganizationId").all {
                identity.string(it)?.let(DataverseConfig::isGuid) == true
            }) throw invalidResponse()
        return discoverEmployeeTable(token)
    }

    suspend fun lookupEmployee(token: String, employeeNumber: String): EmployeeLookup {
        if (employeeNumber.isBlank() || employeeNumber.length > 256 || employeeNumber.any(Char::isISOControl)) {
            throw DataverseFailure("Enter an employee number of up to 256 characters.")
        }
        val entitySet = employeeEntitySet ?: discoverEmployeeTable(token)
        val filter = encode("wg_employeenumber eq '${employeeNumber.replace("'", "''")}'")
        val query = "\$select=wg_orderflowemployeeid,wg_employeename,wg_employeenumber,statecode,statuscode" +
            "&\$filter=$filter&\$top=2"
        val response = try {
            get("$entitySet?$query", token)
        } catch (error: DataverseHttpFailure) {
            if (error.status == 404) employeeEntitySet = null
            throw error
        }
        val rows = response["value"] as? JsonArray ?: throw invalidResponse()
        if (rows.size > 1 || response.containsKey("@odata.nextLink")) {
            throw DataverseFailure("Employee lookup returned more than one match.")
        }
        if (rows.isEmpty()) return EmployeeLookup.Unknown
        val row = rows.single() as? JsonObject ?: throw invalidResponse()
        val id = row.string("wg_orderflowemployeeid")?.takeIf(DataverseConfig::isGuid) ?: throw invalidResponse()
        val name = row.string("wg_employeename") ?: throw invalidResponse()
        val number = row.string("wg_employeenumber") ?: throw invalidResponse()
        val state = row.integer("statecode") ?: throw invalidResponse()
        val status = row.integer("statuscode") ?: throw invalidResponse()
        if (!number.equals(employeeNumber, ignoreCase = true)) throw invalidResponse()
        return EmployeeLookup.Found(id, name, number, state, status)
    }

    private suspend fun discoverEmployeeTable(token: String): String {
        employeeEntitySet = null
        val metadata = get("EntityDefinitions(LogicalName='wg_orderflowemployee')?\$select=EntitySetName", token)
        val set = metadata.string("EntitySetName") ?: throw invalidResponse()
        if (!Regex("[A-Za-z_][A-Za-z0-9_]{0,127}").matches(set)) throw invalidResponse()
        employeeEntitySet = set
        return set
    }

    private suspend fun get(path: String, token: String): JsonObject {
        val uri = URI("${config.environmentUrl}/api/data/v9.2/$path")
        val response = try {
            transport.get(uri, token)
        } catch (_: SocketTimeoutException) {
            throw DataverseFailure("Dataverse request timed out. Try again.")
        } catch (_: SSLException) {
            throw DataverseFailure("Could not establish a trusted HTTPS connection to Dataverse.")
        } catch (_: IOException) {
            throw DataverseFailure("Could not reach Dataverse. Check the network and environment URL.")
        }
        if (response.status in setOf(401, 403)) {
            decodeClaimsChallenge(response.authenticate)?.let { throw DataverseClaimsChallenge(it) }
        }
        if (response.status !in 200..299) throw DataverseHttpFailure(response.status, response.retryAfter)
        return try {
            Json.parseToJsonElement(response.body) as? JsonObject ?: throw invalidResponse()
        } catch (_: IllegalArgumentException) {
            throw invalidResponse()
        }
    }

    private fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}

internal class DataverseHttpFailure(val status: Int, retryAfter: String?) : DataverseFailure(
    when (status) {
        401 -> "Dataverse returned HTTP 401. Use Microsoft Sign In to reauthenticate, then retry."
        403 -> "Dataverse returned HTTP 403. Check consent, Conditional Access, and the account’s Dataverse permissions."
        404 -> "Dataverse returned HTTP 404. Check the environment URL and employee table."
        429 -> retryAfter?.toLongOrNull()?.takeIf { it in 1..86_400 }?.let {
            "Dataverse returned HTTP 429. Try again in $it seconds."
        } ?: "Dataverse returned HTTP 429. Wait before retrying."
        in 300..399 -> "Dataverse returned an unexpected redirect (HTTP $status). Check the environment URL."
        else -> "Dataverse request failed (HTTP $status)."
    }
)

private fun invalidResponse() = DataverseFailure("Dataverse returned an unexpected response.")
private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.integer(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

internal class DataverseClaimsChallenge(val claims: String) :
    DataverseFailure("Dataverse requires additional verification. Use Microsoft Sign In, then retry.")

private val bearerChallenge = Regex("^Bearer\\s+", RegexOption.IGNORE_CASE)
private val insufficientClaims = Regex("(?:^|,)\\s*error\\s*=\\s*\"insufficient_claims\"\\s*(?:,|$)", RegexOption.IGNORE_CASE)
private val encodedClaims = Regex("(?:^|,)\\s*claims\\s*=\\s*\"([A-Za-z0-9+/=_-]+)\"\\s*(?=,|$)", RegexOption.IGNORE_CASE)

private fun decodeClaimsChallenge(header: String?): String? {
    if (header == null || header.length > 8192 || !bearerChallenge.containsMatchIn(header)) return null
    val parameters = header.replaceFirst(bearerChallenge, "")
    if (!insufficientClaims.containsMatchIn(parameters)) return null
    val encoded = encodedClaims.findAll(parameters).singleOrNull()?.groupValues?.get(1) ?: return null
    return runCatching {
        val claims = Base64.getDecoder().decode(encoded.replace('-', '+').replace('_', '/')).toString(Charsets.UTF_8)
        val request = Json.parseToJsonElement(claims) as? JsonObject
        claims.takeIf { request?.keys == setOf("access_token") && request["access_token"] is JsonObject }
    }.getOrNull()
}
