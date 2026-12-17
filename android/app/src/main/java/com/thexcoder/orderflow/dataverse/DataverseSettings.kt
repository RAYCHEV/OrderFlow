package com.thexcoder.orderflow.dataverse

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import com.microsoft.identity.client.exception.MsalException
import com.microsoft.identity.client.exception.MsalUiRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DataverseSettingsState(
    val config: DataverseConfig? = null,
    val busy: Boolean = false,
    val account: String? = null,
    val status: String = "Configuration required",
    val diagnostics: List<String> = emptyList()
)

internal class DataverseSettings(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preferences by lazy { context.getSharedPreferences("dataverse-settings", Context.MODE_PRIVATE) }
    private val mutableState = MutableStateFlow(DataverseSettingsState())
    val state = mutableState.asStateFlow()
    private var loaded = false
    private var auth: DataverseAuth? = null
    private var api: DataverseApi? = null
    private var pendingClaims: String? = null

    fun refresh() = run {
        val config = state.value.config ?: return@run
        refreshAccount(authentication(config))
    }

    fun save(tenant: String, client: String, environment: String) = run {
        val updated = try {
            DataverseConfig.parse(tenant, client, environment)
        } catch (error: IllegalArgumentException) {
            throw DataverseFailure(requireNotNull(error.message))
        }
        val previous = state.value.config
        if (previous == updated) {
            refreshAccount(authentication(updated))
            record("Configuration is already saved.")
            return@run
        }
        if (previous != null) {
            authentication(previous).signOut()
            showAccount(null, "Signed out")
            api = null
            pendingClaims = null
        }
        val updatedAuth = DataverseAuth.create(context, updated)
        val saved = persist(updated)
        if (!saved) throw DataverseFailure("Could not save Dataverse configuration.")
        auth = updatedAuth
        api = null
        pendingClaims = null
        mutableState.update { it.copy(config = updated, account = null, status = "Signed out", diagnostics = emptyList()) }
        record("Configuration saved. Use Microsoft Sign In.")
    }

    fun signIn(activity: Activity, canLaunch: () -> Boolean) = run {
        try {
            val account = authentication(configuration()).signIn(activity, pendingClaims, canLaunch)
            pendingClaims = null
            showAccount(account, "Signed in")
            record("Microsoft sign-in succeeded.")
        } catch (error: Exception) {
            if (error !is CancellationException) showAccount(null, "Microsoft sign-in needs attention")
            throw error
        }
    }

    fun signOut() = run {
        authentication(configuration()).signOut()
        api = null
        pendingClaims = null
        showAccount(null, "Signed out")
        record("Signed out of OrderFlow’s Microsoft connection.")
    }

    fun testConnection() = run {
        withDataverse { api, token ->
            val entitySet = api.testConnection(token)
            record("WhoAmI succeeded. Employee entity set verified ($entitySet).")
        }
    }

    fun testEmployee(number: String) = run {
        withDataverse { api, token ->
            val message = when (val result = api.lookupEmployee(token, number)) {
                EmployeeLookup.Unknown -> "Employee lookup found no matching employee."
                is EmployeeLookup.Found -> if (result.eligible) "Employee found and active."
                else "Employee found and inactive or ineligible."
            }
            record(message)
        }
    }

    fun clearDiagnostics() {
        if (!state.value.busy) mutableState.update { it.copy(diagnostics = emptyList()) }
    }

    private fun run(operation: suspend () -> Unit) {
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true) }
        scope.launch {
            try {
                load()
                operation()
            } catch (error: CancellationException) {
                throw error
            } catch (error: DataverseClaimsChallenge) {
                pendingClaims = error.claims
                showAccount(state.value.account, "Microsoft verification required")
                record(requireNotNull(error.message))
            } catch (error: DataverseFailure) {
                record(requireNotNull(error.message))
            } catch (error: MsalException) {
                if (error is MsalUiRequiredException || state.value.status == "Checking Microsoft account") {
                    showAccount(state.value.account, "Microsoft sign-in required")
                }
                record(msalDiagnostic(error))
            } catch (_: Exception) {
                record("Dataverse operation could not be completed.")
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }

    private suspend fun load() {
        if (loaded) return
        val config = withContext(Dispatchers.IO) {
            val tenant = preferences.getString("tenant", null) ?: return@withContext null
            val client = preferences.getString("client", "").orEmpty()
            val environment = preferences.getString("environment", "").orEmpty()
            runCatching { DataverseConfig.parse(tenant, client, environment) }.getOrNull()
        }
        mutableState.update { it.copy(config = config, status = if (config == null) "Configuration required" else "Checking Microsoft account") }
        loaded = true
    }

    // The return value of commit lets the controller publish only configurations that were saved.
    @SuppressLint("UseKtx")
    private suspend fun persist(config: DataverseConfig) = withContext(Dispatchers.IO) {
        preferences.edit()
            .putString("tenant", config.tenantId)
            .putString("client", config.clientId)
            .putString("environment", config.environmentUrl)
            .commit()
    }

    private fun configuration() = state.value.config ?: throw DataverseFailure("Save Dataverse configuration first.")

    private suspend fun authentication(config: DataverseConfig): DataverseAuth =
        auth ?: DataverseAuth.create(context, config).also { auth = it }

    private suspend fun refreshAccount(auth: DataverseAuth) {
        val current = auth.account()
        when {
            current == null -> showAccount(null, "Signed out")
            DataverseAuth.isSystemAccount(current) -> showAccount(current.username,
                if (pendingClaims == null) "Microsoft account available" else "Microsoft verification required")
            else -> showAccount(null, "Sign in with the OrderFlow Microsoft account")
        }
    }

    private suspend fun withDataverse(operation: suspend (DataverseApi, String) -> Unit) {
        val config = configuration()
        val auth = authentication(config)
        val current = auth.account()
        if (current == null || !DataverseAuth.isSystemAccount(current)) {
            showAccount(null, "Microsoft sign-in required")
            throw DataverseFailure("Use Microsoft Sign In before testing Dataverse.")
        }
        pendingClaims?.let { throw DataverseClaimsChallenge(it) }
        val api = api ?: DataverseApi(config).also { api = it }
        val token = auth.token(current)
        showAccount(current.username, "Signed in")
        try {
            operation(api, token)
        } catch (error: DataverseHttpFailure) {
            if (error.status != 401) throw error
            try {
                operation(api, auth.token(current, forceRefresh = true))
            } catch (retry: DataverseHttpFailure) {
                if (retry.status == 401) showAccount(current.username, "Microsoft sign-in required")
                throw retry
            }
        }
    }

    private fun showAccount(account: String?, status: String) {
        mutableState.update { it.copy(account = account, status = status) }
    }

    private fun record(message: String) {
        mutableState.update { it.copy(diagnostics = (listOf(message) + it.diagnostics).take(20)) }
    }
}
