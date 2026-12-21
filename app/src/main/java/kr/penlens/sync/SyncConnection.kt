package kr.penlens.sync

import android.content.Context
import kr.penlens.provider.Credentials
import kr.penlens.assist.NearbyFolder
import kr.penlens.error.ErrorCode
import kr.penlens.error.line


internal class SyncConnection(context: Context) {
    private val credentials = Credentials(context.applicationContext)
    val nearby get() = credentials.value("nearby.pin").isNotBlank()
    val connected: Boolean get() = nearby ||
        (credentials.value("webdav.url").isNotBlank() && credentials.value("webdav.user").isNotBlank())

    val lastSuccess: Long? get() = credentials.value(when {
        nearby -> "nearby.last"
        else -> "webdav.last"
    }).toLongOrNull()

    fun target(version: Long): CloudTarget? {
        if (nearby) return NearbyFolder.saved(credentials)?.let(NearbyFolder::target)
        val url = credentials.value("webdav.url")
        val user = credentials.value("webdav.user")
        if (url.isBlank() || user.isBlank()) return null
        val password = credentials.secret("webdav.password")?.takeIf { it.isNotBlank() }
            ?: throw SyncAuthorizationRequired(ErrorCode.DRV_529.line())
        return WebDavConfig(url, user, password)
    }

    fun succeeded(target: CloudTarget, now: Long) {
        credentials.setValue(when (target) { is NearbyTarget -> "nearby.last"; is WebDavConfig -> "webdav.last" }, now.toString())
    }
}
