package kr.penlens.provider

import android.accounts.Account
import android.app.Activity
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import kr.penlens.sync.DriveTokens
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.ErrorLine
import kr.penlens.error.ErrorText
import kr.penlens.error.line

internal class GoogleDriveAuth(context: Context) {
    private val context = context.applicationContext
    private val client get() = Identity.getAuthorizationClient(context)

    fun begin(activity: Activity, done: (Result<AuthorizationResult>) -> Unit) {
        Identity.getAuthorizationClient(activity).authorize(request(null, AuthorizationRequest.Prompt.SELECT_ACCOUNT))
            .addOnSuccessListener { done(Result.success(it)) }
            .addOnFailureListener { done(Result.failure(it)) }
    }

    fun finish(data: Intent?): AuthorizationResult = client.getAuthorizationResultFromIntent(data)

    fun tokens(email: String): DriveTokens = object : DriveTokens {
        override fun token(): String {
            val result = wait(client.authorize(request(email.ifBlank { null })))
            if (result.hasResolution()) throw CodedIOException(ErrorCode.DRV_501)
            return result.accessToken?.takeIf { it.isNotBlank() } ?: throw CodedIOException(ErrorCode.DRV_502)
        }
        override fun refused(token: String) {
            runCatching { wait(client.clearToken(ClearTokenRequest.builder().setToken(token).build())) }
        }
        override fun toString() = "DriveTokens"
    }

    private fun request(email: String?, prompt: Int = AuthorizationRequest.Prompt.NOT_SET) =
        AuthorizationRequest.builder().setRequestedScopes(listOf(SCOPE)).apply {
            if (email != null) setAccount(Account(email, ACCOUNT_TYPE))
            if (prompt != AuthorizationRequest.Prompt.NOT_SET) setPrompt(prompt)
        }.build()

    private fun <T> wait(task: Task<T>): T = try {
        Tasks.await(task, 30, TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
        throw CodedIOException(line(e.cause ?: e), e)
    } catch (_: TimeoutException) {
        throw CodedIOException(ErrorCode.DRV_503)
    }

    companion object {
        private const val ACCOUNT_TYPE = "com.google"
        private val SCOPE = Scope("https://www.googleapis.com/auth/drive.appdata")

        fun line(error: Throwable): ErrorLine = when ((error as? ApiException)?.statusCode) {
            CommonStatusCodes.CANCELED -> ErrorCode.DRV_558.line()
            CommonStatusCodes.NETWORK_ERROR -> ErrorCode.DRV_559.line()
            CommonStatusCodes.DEVELOPER_ERROR -> ErrorCode.DRV_560.line()
            CommonStatusCodes.SIGN_IN_REQUIRED -> ErrorCode.DRV_561.line()
            null -> ErrorText.carry(error, ErrorCode.DRV_562.line())
            else -> ErrorCode.DRV_563.line((error as ApiException).statusCode)
        }
    }
}
