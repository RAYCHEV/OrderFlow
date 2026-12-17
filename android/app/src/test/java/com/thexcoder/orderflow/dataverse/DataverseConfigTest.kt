package com.thexcoder.orderflow.dataverse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DataverseConfigTest {
    @Test fun normalizesTenantClientAndEnvironment() {
        val config = DataverseConfig.parse(" ${TENANT.uppercase()} ", CLIENT, " HTTPS://WORK.crm11.dynamics.com/ ")
        assertEquals(TENANT, config.tenantId)
        assertEquals(CLIENT, config.clientId)
        assertEquals("https://login.microsoftonline.com/$TENANT", config.authority)
        assertEquals("https://work.crm11.dynamics.com", config.environmentUrl)
        assertEquals("https://work.crm11.dynamics.com/user_impersonation", config.scope)
    }

    @Test fun apiHostUsesOrganizationScope() {
        val config = DataverseConfig.parse(TENANT, CLIENT, "https://work.api.crm4.dynamics.com")
        assertEquals("https://work.api.crm4.dynamics.com", config.environmentUrl)
        assertEquals("https://work.crm4.dynamics.com/user_impersonation", config.scope)
    }

    @Test fun rejectsInvalidTenantAndClient() {
        for (input in listOf("", "common", "organizations", "1-1-1-1-1", "00000000-0000-0000-0000-000000000000")) {
            assertThrows(input, IllegalArgumentException::class.java) {
                DataverseConfig.parse(input, CLIENT, ENVIRONMENT)
            }
            assertThrows(input, IllegalArgumentException::class.java) {
                DataverseConfig.parse(TENANT, input, ENVIRONMENT)
            }
        }
    }

    @Test fun rejectsUntrustedOrAmbiguousEndpoints() {
        val inputs = listOf(
            "", "http://work.crm11.dynamics.com", "https://work.crm11.dynamics.com.evil.org",
            "https://evil.org/work.crm11.dynamics.com", "https://work.crm11.dynamics.com@evil.org",
            "https://evil.org@work.crm11.dynamics.com", "https://work.crm11.dynamics.com:443",
            "https://work.crm11.dynamics.com:", "https://work.crm11.dynamics.com/api/data/v9.2",
            "https://work.crm11.dynamics.com/%2f", "https://work.crm11.dynamics.com?",
            "https://work.crm11.dynamics.com#fragment", "https://work.crm11.dynamics.com.",
            "https://crm11.dynamics.com", "https://work.sub.crm11.dynamics.com",
            "https://work.crm999.dynamics.com", "https://127.0.0.1"
        )
        for (input in inputs) {
            assertThrows(input, IllegalArgumentException::class.java) {
                DataverseConfig.parse(TENANT, CLIENT, input)
            }
        }
    }
}

internal const val TENANT = "aaaaaaaa-1111-2222-3333-444444444444"
internal const val CLIENT = "bbbbbbbb-1111-2222-3333-444444444444"
internal const val ENVIRONMENT = "https://work.crm11.dynamics.com"
