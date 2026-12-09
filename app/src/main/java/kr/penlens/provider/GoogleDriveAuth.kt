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
            if (result.hasResolution()) throw IOException("Google Drive 권한을 다시 확인해야 해요. 설정에서 Google Drive를 다시 연결해 주세요.")
            return result.accessToken?.takeIf { it.isNotBlank() } ?: throw IOException("Google 계정 권한을 받지 못했어요.")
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
        throw IOException(message(e.cause ?: e), e)
    } catch (_: TimeoutException) {
        throw IOException("Google Play 서비스가 응답하지 않아요. 잠시 뒤 다시 해 주세요.")
    }

    companion object {
        private const val ACCOUNT_TYPE = "com.google"
        private val SCOPE = Scope("https://www.googleapis.com/auth/drive.appdata")

        fun message(error: Throwable): String = when ((error as? ApiException)?.statusCode) {
            CommonStatusCodes.CANCELED -> "Google 계정 연결을 취소했어요."
            CommonStatusCodes.NETWORK_ERROR -> "인터넷 연결을 확인해 주세요."
            CommonStatusCodes.DEVELOPER_ERROR ->
                "Google Cloud에 이 앱의 Android OAuth 클라이언트(패키지 이름과 서명 SHA-1)가 등록되지 않았어요."
            CommonStatusCodes.SIGN_IN_REQUIRED -> "Google 계정에 로그인해 주세요."
            null -> error.message?.takeIf { it.isNotBlank() } ?: "Google 계정에 연결하지 못했어요."
            else -> "Google 계정에 연결하지 못했어요. (코드 ${(error as ApiException).statusCode})"
        }
    }
}
