package kr.penlens.sync

import android.content.Context
import kr.penlens.provider.Credentials
import kr.penlens.provider.GoogleDriveAuth
import kr.penlens.ui.MainActivity

internal class SyncConnection(context: Context) {
    private val credentials = Credentials(context.applicationContext)
    private val auth = GoogleDriveAuth(context.applicationContext)
    val connected: Boolean get() = MainActivity.testDrive != null || credentials.value("drive.id").isNotBlank() ||
        (credentials.value("webdav.url").isNotBlank() && credentials.value("webdav.user").isNotBlank())

    fun driveSealed(): Boolean? = if (credentials.value("drive.id").isBlank() && MainActivity.testDrive == null) null
        else DriveSeal.decode(credentials.secret("drive.seal")) != null

    val lastSuccess: Long? get() = credentials.value(if (MainActivity.testDrive != null ||
        credentials.value("drive.id").isNotBlank()) "drive.last" else "webdav.last").toLongOrNull()

    @Volatile private var drive: Pair<Long, GoogleDriveTarget>? = null
    fun target(version: Long): CloudTarget? {
        MainActivity.testDrive?.let { return it }
        if (credentials.value("drive.id").isNotBlank()) {
            drive?.takeIf { it.first == version }?.let { return it.second }
            val source = auth.tokens(credentials.value("drive.account"))
            val tokens = object : DriveTokens {
                override fun token(): String = try { source.token() } catch (error: java.io.IOException) {
                    val message = error.message.orEmpty()
                    if ("다시 연결" in message || "로그인" in message || "권한을 받지 못" in message)
                        throw SyncAuthorizationRequired(message)
                    throw error
                }
                override fun refused(token: String) = source.refused(token)
            }
            return GoogleDriveTarget(tokens, seal = DriveSeal.decode(credentials.secret("drive.seal")), accountId = credentials.value("drive.id")).also { drive = version to it }
        }
        val url = credentials.value("webdav.url")
        val user = credentials.value("webdav.user")
        if (url.isBlank() || user.isBlank()) return null
        val password = credentials.secret("webdav.password")?.takeIf { it.isNotBlank() }
            ?: throw SyncAuthorizationRequired("WebDAV 앱 비밀번호를 다시 저장해 주세요.")
        return WebDavConfig(url, user, password)
    }

    fun succeeded(target: CloudTarget, now: Long) {
        credentials.setValue(if (target is GoogleDriveTarget) "drive.last" else "webdav.last", now.toString())
        if (target is GoogleDriveTarget) credentials.setValue("drive.crypto", if (target.seal == null) "plain" else "sealed")
    }
    fun cryptoFailure(error: Throwable) {
        if (error is DriveLocked) credentials.setValue("drive.crypto", "locked")
        if (error is DriveUnsealed) credentials.setValue("drive.crypto", "unsealed")
    }
}
