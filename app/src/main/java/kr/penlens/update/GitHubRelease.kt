package kr.penlens.update

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.requireCoded

internal object GitHubRelease {
    const val PACKAGE = "kr.penbrim.tablet"
    const val APK = "Penbrim.apk"
    const val MANIFEST = "penbrim-update.json"
    const val PUBLIC_REPO = "JHKS24/penbrim"
    const val LEGACY_REPO = "JHKS24/penlens-site"
    const val LECTERN_REPO = "JHKS24/lectern"
    private const val API = "api.github.com"
    private val cdn = setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com")
    private const val MAX_APK = UpdateDownload.MAX_APK
    private val repoPattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?/[A-Za-z0-9._-]{1,100}")
    private val fineGrained = Regex("github_pat_[A-Za-z0-9_]{30,240}")
    private val hashPattern = Regex("[a-fA-F0-9]{64}")

    data class Update(val code: Long, val version: String, val size: Long, val sha256: String, val asset: Long)

    fun repository(raw: String): String {
        val cleaned = raw.trim().removePrefix("https://github.com/").trimEnd('/').removeSuffix(".git")
        requireCoded(repoPattern.matches(cleaned) && cleaned.substringAfter('/') !in setOf(".", ".."), ErrorCode.UPD_501)
        return cleaned
    }

    fun effective(saved: String): String =
        if (saved.isBlank() || saved.equals(LEGACY_REPO, ignoreCase = true) || saved.trim().equals(LECTERN_REPO, ignoreCase = true)) PUBLIC_REPO else saved

    fun stored(raw: String): String {
        if (raw.isBlank()) return ""
        val repo = repository(raw)
        return if (repo.equals(PUBLIC_REPO, ignoreCase = true) || repo.equals(LEGACY_REPO, ignoreCase = true) || repo.equals(LECTERN_REPO, ignoreCase = true)) "" else repo
    }

    fun validateToken(token: String) {
        requireCoded(fineGrained.matches(token), ErrorCode.UPD_502)
    }

    fun fetch(repository: String, token: String?): Update? {
        val repo = repository(repository)
        val path = "/repos/$repo/releases"
        val latest = stream(URI("https://$API$path/latest"), token, "application/vnd.github+json", false, true) {
            JSONObject(String(readBounded(it, 768 * 1024), Charsets.UTF_8))
        } ?: return null
        if (latest.opt("draft") != false || latest.opt("prerelease") != false) return null
        val assets = latest.optJSONArray("assets") ?: throw invalid()
        if (assets.length() > 200) throw invalid()
        fun assetId(name: String): Long {
            val entries = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
                .filter { it.optString("name") == name && it.optString("state") == "uploaded" }
            return number(entries.singleOrNull()?.opt("id")).takeIf { it > 0 } ?: throw invalid()
        }
        val manifestAsset = assetId(MANIFEST)
        val apkAsset = assetId(APK)
        return stream(URI("https://$API$path/assets/$manifestAsset"), token, "application/octet-stream", true, false) {
            val json = JSONObject(String(readBounded(it, 8 * 1024), Charsets.UTF_8))
            parse(json, apkAsset)
        } ?: throw invalid()
    }

    internal fun parse(json: JSONObject, id: Long, channel: String = "public"): Update {
        if (json.optString("channel", "public") != channel) throw invalid()
        val code = number(json.opt("versionCode"))
        val size = number(json.opt("size"))
        val version = (json.opt("versionName") as? String)?.takeIf { Regex("[A-Za-z0-9._+\u002D]{1,50}").matches(it) }
            ?: throw invalid()
        val sha = (json.opt("sha256") as? String)?.takeIf(hashPattern::matches)?.lowercase(Locale.ROOT) ?: throw invalid()
        if (json.opt("packageName") != PACKAGE || json.opt("file") != APK || code !in 1..Int.MAX_VALUE.toLong() ||
            size !in 1..MAX_APK || id <= 0) throw invalid()
        return Update(code, version, size, sha, id)
    }

    private fun number(value: Any?): Long = when (value) {
        is Long -> value
        is Int -> value.toLong()
        else -> -1L
    }

    fun download(repository: String, token: String?, update: Update, file: File) {
        val repo = repository(repository)
        val host = URI("https://$API/repos/$repo/releases/assets/${update.asset}")
        stream(host, token, "application/octet-stream", true, false) { input ->
            UpdateDownload.copy(input, file, update)
        } ?: throw invalid()
    }

    internal fun allowed(uri: URI, allowApi: Boolean): Boolean =
        uri.scheme == "https" && uri.rawUserInfo == null && uri.rawFragment == null &&
            (uri.port == -1 || uri.port == 443) &&
            (uri.host in cdn || (allowApi && uri.host == API))

    private fun <T> stream(url: URI, token: String?, accept: String, redirects: Boolean, noRelease: Boolean,
                           read: (InputStream) -> T): T? {
        require(allowed(url, true) && url.host == API)
        var uri = url
        for (depth in 0..3) {
            val conn = uri.toURL().openConnection() as HttpsURLConnection
            try {
                conn.setRequestProperty("Accept", accept)
                conn.setRequestProperty("Accept-Encoding", "identity")
                conn.setRequestProperty("User-Agent", "Penbrim-Updater")
                conn.useCaches = false
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 12_000
                conn.readTimeout = 20_000
                if (depth == 0 && uri.host == API) {
                    conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                    if (token != null) {
                        validateToken(token)
                        conn.setRequestProperty("Authorization", "Bearer $token")
                    }
                }
                when (val status = conn.responseCode) {
                    200 -> return conn.inputStream.use(read)
                    301, 302, 303, 307, 308 -> {
                        val next = conn.getHeaderField("Location") ?: throw invalid()
                        if (!redirects || depth == 3 || next.length > 8192) throw invalid()
                        val target = runCatching { uri.resolve(next) }.getOrNull() ?: throw invalid()
                        if (!allowed(target, false)) throw invalid()
                        uri = target
                    }
                    404 -> if (noRelease) return null else throw invalid()
                    401, 403 -> throw CodedIOException(ErrorCode.UPD_503)
                    else -> throw CodedIOException(ErrorCode.UPD_504, status)
                }
            } finally {
                conn.disconnect()
            }
        }
        throw invalid()
    }

    private fun readBounded(input: InputStream, limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            if (output.size() + count > limit) throw invalid()
            output.write(buffer, 0, count)
        }
    }

    private fun invalid() = CodedIOException(ErrorCode.UPD_505)
    internal fun ByteArray.toHex() = joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
}
