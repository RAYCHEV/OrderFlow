package com.thexcoder.orderflow.dataverse

import java.net.URI
import java.net.UnknownHostException
import java.net.SocketTimeoutException
import java.util.Base64
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.net.ssl.SSLException

class DataverseApiTest {
    private val config = DataverseConfig.parse(TENANT, CLIENT, ENVIRONMENT)
    private val table = """{"EntitySetName":"wg_actual_entity_set"}"""
    private val identity = """{"UserId":"$TENANT","BusinessUnitId":"$CLIENT","OrganizationId":"$TENANT"}"""

    @Test fun connectionValidatesIdentityAndDiscoversEntitySet() = runTest {
        val paths = mutableListOf<String>()
        val api = DataverseApi(config) { uri, token ->
            paths += uri.toString()
            assertEquals("sample-token", token)
            DataverseHttpResponse(200, if (paths.size == 1) identity else table)
        }
        assertEquals("wg_actual_entity_set", api.testConnection("sample-token"))
        assertEquals(listOf(
            "$ENVIRONMENT/api/data/v9.2/WhoAmI",
            "$ENVIRONMENT/api/data/v9.2/EntityDefinitions(LogicalName='wg_orderflowemployee')?\$select=EntitySetName"
        ), paths)
    }

    @Test fun activeLookupPreservesLeadingZerosAndReusesDiscoveredEntitySet() = runTest {
        val paths = mutableListOf<URI>()
        val api = DataverseApi(config) { uri, _ ->
            paths += uri
            DataverseHttpResponse(200, if (paths.size == 1) table else row("001111", state = 0))
        }
        val result = api.lookupEmployee("sample-token", "001111") as EmployeeLookup.Found
        assertEquals(EmployeeLookup.Found(CLIENT, "Example Employee", "001111", 0, 1), result)
        assertTrue(result.eligible)
        assertEquals("/api/data/v9.2/wg_actual_entity_set", paths.last().path)
        assertTrue(paths.last().rawQuery.contains("wg_employeenumber%20eq%20%27001111%27"))
        api.lookupEmployee("sample-token", "001111")
        assertEquals(paths[1], paths[2])
    }

    @Test fun inactiveAndOtherStateValuesAreIneligible() = runTest {
        for (state in listOf(1, 2)) {
            val api = lookupApi(row("1111", state))
            assertFalse((api.lookupEmployee("sample-token", "1111") as EmployeeLookup.Found).eligible)
        }
    }

    @Test fun emptyResultIsUnknown() = runTest {
        assertEquals(EmployeeLookup.Unknown, lookupApi("""{"value":[]}""").lookupEmployee("sample-token", "1111"))
    }

    @Test fun queryEscapesODataApostrophesAndEncodesParameters() = runTest {
        val number = "001'O &+#/?=%"
        val api = DataverseApi(config) { uri, _ ->
            if (uri.path.contains("EntityDefinitions")) {
                DataverseHttpResponse(200, table)
            } else {
                assertTrue(uri.rawQuery.contains("&\$filter=wg_employeenumber%20eq%20%27001%27%27O%20%26%2B%23%2F%3F%3D%25%27&\$top=2"))
                assertEquals(null, uri.fragment)
                DataverseHttpResponse(200, row(number, state = 0))
            }
        }
        assertEquals(number, (api.lookupEmployee("sample-token", number) as EmployeeLookup.Found).number)
    }

    @Test fun rejectsMalformedOrAmbiguousResults() = runTest {
        val duplicate = """{"value":[{},{}]}"""
        val badNumber = row("1111", 0).replace(""""1111"""", "1111")
        for (body in listOf("not JSON", "[]", "{}", duplicate, badNumber, row("different", 0))) {
            expectFailure { lookupApi(body).lookupEmployee("sample-token", "1111") }
        }
        expectFailure {
            DataverseApi(config) { _, _ -> DataverseHttpResponse(200, "{}") }.testConnection("sample-token")
        }
    }

    @Test fun rejectsUntrustedMetadataBeforeConstructingLookupUrl() = runTest {
        var calls = 0
        val api = DataverseApi(config) { _, _ ->
            calls++
            DataverseHttpResponse(200, """{"EntitySetName":"../WhoAmI?override=true"}""")
        }
        expectFailure { api.lookupEmployee("sample-token", "1111") }
        assertEquals(1, calls)
    }

    @Test fun mapsHttpErrorsWithoutLeakingResponseBodies() = runTest {
        for (code in listOf(302, 401, 403, 404, 429, 500)) {
            val api = DataverseApi(config) { _, _ -> DataverseHttpResponse(code, "private server details", "30") }
            val failure = expectFailure { api.testConnection("sample-token") }
            assertEquals(code, (failure as DataverseHttpFailure).status)
            assertTrue(failure.message.orEmpty().contains("HTTP $code"))
            assertFalse(failure.message.orEmpty().contains("private server details"))
            if (code == 429) assertTrue(failure.message.orEmpty().contains("30 seconds"))
        }
    }

    @Test fun mapsNetworkFailuresWithoutLeakingExceptions() = runTest {
        val failures = listOf(
            UnknownHostException("private server") to "network",
            SocketTimeoutException("private server") to "timed out",
            SSLException("private server") to "trusted HTTPS"
        )
        for ((error, expected) in failures) {
            val failure = expectFailure {
                DataverseApi(config) { _, _ -> throw error }.testConnection("sample-token")
            }
            assertTrue(failure.message.orEmpty().contains(expected))
            assertFalse(failure.message.orEmpty().contains("private server"))
        }
    }

    @Test fun passesOnlyValidBearerClaimsChallengesToMsal() = runTest {
        val claims = """{"access_token":{"sample":{"essential":true}}}"""
        val encoded = Base64.getEncoder().encodeToString(claims.toByteArray())
        val header = """Bearer authorization_uri="https://unrelated.example", error="insufficient_claims", claims="$encoded""""
        val api = DataverseApi(config) { _, _ -> DataverseHttpResponse(401, authenticate = header) }
        val error = expectFailure { api.testConnection("sample-token") } as DataverseClaimsChallenge
        assertEquals(claims, error.claims)
        assertFalse(error.message.orEmpty().contains(encoded))
        val malformed = DataverseApi(config) { _, _ ->
            DataverseHttpResponse(401, authenticate = header.replace(encoded, "bad"))
        }
        assertEquals(401, (expectFailure { malformed.testConnection("sample-token") } as DataverseHttpFailure).status)
    }

    private fun lookupApi(body: String) = DataverseApi(config) { uri, _ ->
        DataverseHttpResponse(200, if (uri.path.contains("EntityDefinitions")) table else body)
    }

    private fun row(number: String, state: Int) =
        """{"value":[{"wg_orderflowemployeeid":"$CLIENT","wg_employeename":"Example Employee","wg_employeenumber":"$number","statecode":$state,"statuscode":1}]}"""

    private suspend fun expectFailure(operation: suspend () -> Unit): DataverseFailure {
        try {
            operation()
        } catch (error: DataverseFailure) {
            return error
        }
        throw AssertionError("Expected a Dataverse failure")
    }
}
