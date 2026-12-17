package com.thexcoder.orderflow.dataverse

import android.content.Intent
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.microsoft.identity.client.BrowserTabActivity
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DataverseAuthTest {
    @Test fun registeredRedirectResolvesAndMsalInitializesWithRuntimeConfiguration() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val redirect = Intent(Intent.ACTION_VIEW, Uri.parse(DataverseConfig.REDIRECT_URI))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .setPackage(context.packageName)
        val handler = context.packageManager.resolveActivity(redirect, 0)
        assertEquals(BrowserTabActivity::class.java.name, handler?.activityInfo?.name)

        val config = DataverseConfig.parse(
            "aaaaaaaa-1111-2222-3333-444444444444",
            "bbbbbbbb-1111-2222-3333-444444444444",
            "https://example.crm11.dynamics.com"
        )
        withTimeout(20_000) { DataverseAuth.create(context, config) }
        Unit
    }

    @Test fun settingsSaveRuntimeConfigurationAndRejectInvalidReplacement() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val preferenceName = "dataverse-test-${UUID.randomUUID()}"
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences(if (name == "dataverse-settings") preferenceName else name, mode)
        }
        try {
            val settings = DataverseSettings(context)
            val tenant = "aaaaaaaa-1111-2222-3333-444444444444"
            val client = "bbbbbbbb-1111-2222-3333-444444444444"
            val environment = "https://example.crm11.dynamics.com"
            withContext(Dispatchers.Main) { settings.save(tenant, client, environment) }
            val saved = withTimeout(20_000) { settings.state.first { !it.busy } }
            assertEquals(DataverseConfig.parse(tenant, client, environment), saved.config)
            val preferences = target.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
            assertEquals(environment, preferences.getString("environment", null))

            withContext(Dispatchers.Main) { settings.save(tenant, client, "https://example.invalid") }
            val rejected = withTimeout(20_000) { settings.state.first { !it.busy } }
            assertEquals(saved.config, rejected.config)
            assertEquals(environment, preferences.getString("environment", null))
            assertTrue(rejected.diagnostics.first().startsWith("Enter the HTTPS Dataverse organization URL"))
        } finally {
            target.deleteSharedPreferences(preferenceName)
        }
    }
}
