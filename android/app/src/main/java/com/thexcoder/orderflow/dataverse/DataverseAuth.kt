package com.thexcoder.orderflow.dataverse

import android.app.Activity
import android.content.Context
import com.microsoft.identity.client.AcquireTokenSilentParameters
import com.microsoft.identity.client.AcquireTokenParameters
import com.microsoft.identity.client.AuthenticationCallback
import com.microsoft.identity.client.IAccount
import com.microsoft.identity.client.IAuthenticationResult
import com.microsoft.identity.client.IPublicClientApplication
import com.microsoft.identity.client.ISingleAccountPublicClientApplication
import com.microsoft.identity.client.Logger
import com.microsoft.identity.client.PublicClientApplication
import com.microsoft.identity.client.SignInParameters
import com.microsoft.identity.client.SilentAuthenticationCallback
import com.microsoft.identity.client.claims.ClaimsRequest
import com.microsoft.identity.client.exception.MsalClientException
import com.microsoft.identity.client.exception.MsalException
import com.microsoft.identity.client.exception.MsalUiRequiredException
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject

internal class DataverseAuth(
    private val config: DataverseConfig,
    private val client: ISingleAccountPublicClientApplication
) {
    suspend fun account(): IAccount? = suspendCancellableCoroutine { continuation ->
        client.getCurrentAccountAsync(object : ISingleAccountPublicClientApplication.CurrentAccountCallback {
            override fun onAccountLoaded(activeAccount: IAccount?) { continuation.resume(activeAccount) }
            override fun onAccountChanged(priorAccount: IAccount?, currentAccount: IAccount?) = Unit
            override fun onError(exception: MsalException) { continuation.resumeWithException(exception) }
        })
    }

    suspend fun signIn(activity: Activity, claims: String?, canLaunch: () -> Boolean): String {
        var current = account()
        if (current != null && !isSystemAccount(current)) {
            if (!canLaunch()) throw DataverseFailure("Unlock administrator settings to start Microsoft Sign In.")
            signOut()
            current = null
        }
        if (!canLaunch() || activity.isFinishing || activity.isDestroyed) {
            throw DataverseFailure("Unlock administrator settings to start Microsoft Sign In.")
        }
        val result = suspendCancellableCoroutine { continuation ->
            val callback = object : AuthenticationCallback {
                override fun onSuccess(result: IAuthenticationResult) { continuation.resume(result) }
                override fun onError(exception: MsalException) { continuation.resumeWithException(exception) }
                override fun onCancel() {
                    continuation.resumeWithException(DataverseFailure("Microsoft sign-in was cancelled."))
                }
            }
            if (current != null && claims != null) {
                client.acquireToken(AcquireTokenParameters.Builder()
                    .startAuthorizationFromActivity(activity)
                    .forAccount(current)
                    .fromAuthority(config.authority)
                    .withScopes(listOf(config.scope))
                    .withClaims(ClaimsRequest.getClaimsRequestFromJsonString(claims))
                    .withCallback(callback)
                    .build())
                return@suspendCancellableCoroutine
            }
            val parameters = SignInParameters.builder()
                .withActivity(activity)
                .withLoginHint(DataverseConfig.SYSTEM_ACCOUNT)
                .withScopes(listOf(config.scope))
                .withCallback(callback)
                .build()
            if (current == null) client.signIn(parameters) else client.signInAgain(parameters)
        }
        verify(result)
        return result.account.username
    }

    suspend fun token(current: IAccount, forceRefresh: Boolean = false): String {
        if (!isSystemAccount(current)) throw DataverseFailure("Sign in with the configured OrderFlow Microsoft account.")
        val result = suspendCancellableCoroutine { continuation ->
            client.acquireTokenSilentAsync(
                AcquireTokenSilentParameters.Builder()
                    .forAccount(current)
                    .fromAuthority(config.authority)
                    .withScopes(listOf(config.scope))
                    .forceRefresh(forceRefresh)
                    .withCallback(object : SilentAuthenticationCallback {
                        override fun onSuccess(result: IAuthenticationResult) { continuation.resume(result) }
                        override fun onError(exception: MsalException) { continuation.resumeWithException(exception) }
                    })
                    .build()
            )
        }
        verify(result)
        return result.accessToken
    }

    private suspend fun verify(result: IAuthenticationResult) {
        if (!isSystemAccount(result.account) || !config.tenantId.equals(result.tenantId, ignoreCase = true)) {
            signOut()
            throw DataverseFailure("Use the OrderFlow Microsoft account in the configured tenant.")
        }
    }

    suspend fun signOut(): Unit = suspendCancellableCoroutine { continuation ->
        client.signOut(object : ISingleAccountPublicClientApplication.SignOutCallback {
            override fun onSignOut() { continuation.resume(Unit) }
            override fun onError(exception: MsalException) {
                if (exception.errorCode == MsalClientException.NO_CURRENT_ACCOUNT) continuation.resume(Unit)
                else continuation.resumeWithException(exception)
            }
        })
    }

    companion object {
        fun isSystemAccount(account: IAccount) =
            DataverseConfig.SYSTEM_ACCOUNT.equals(account.username, ignoreCase = true)

        suspend fun create(context: Context, config: DataverseConfig): DataverseAuth {
            Logger.getInstance().setEnablePII(false)
            Logger.getInstance().setEnableLogcatLog(false)
            val file = withContext(Dispatchers.IO) {
                val json = buildJsonObject {
                    put("client_id", config.clientId)
                    put("redirect_uri", DataverseConfig.REDIRECT_URI)
                    put("account_mode", "SINGLE")
                    put("authorization_user_agent", "BROWSER")
                    put("broker_redirect_uri_registered", true)
                    put("client_capabilities", "CP1")
                    putJsonArray("authorities") {
                        addJsonObject {
                            put("type", "AAD")
                            put("default", true)
                            putJsonObject("audience") {
                                put("type", "AzureADMyOrg")
                                put("tenant_id", config.tenantId)
                            }
                        }
                    }
                }
                File.createTempFile("orderflow-msal-", ".json", context.cacheDir).apply {
                    writeText(json.toString())
                }
            }
            try {
                return suspendCancellableCoroutine { continuation ->
                    PublicClientApplication.createSingleAccountPublicClientApplication(
                        context, file, object : IPublicClientApplication.ISingleAccountApplicationCreatedListener {
                            override fun onCreated(application: ISingleAccountPublicClientApplication) {
                                continuation.resume(DataverseAuth(config, application))
                            }

                            override fun onError(exception: MsalException) {
                                continuation.resumeWithException(exception)
                            }
                        }
                    )
                }
            } finally {
                withContext(Dispatchers.IO) { file.delete() }
            }
        }
    }
}

internal fun msalDiagnostic(error: MsalException): String = when {
    error is MsalUiRequiredException -> "Microsoft requires interaction. Use Microsoft Sign In to continue."
    error.errorCode in setOf("device_network_not_available", "io_error") ->
        "Could not reach Microsoft. Check the network and try again."
    error.errorCode == "redirect_uri_validation_error" ->
        "MSAL rejected the redirect URI. Verify the installed APK signing certificate and the Entra Android registration."
    else -> "Microsoft authentication failed. Check the Entra registration, tenant policy, or broker and try again."
}
