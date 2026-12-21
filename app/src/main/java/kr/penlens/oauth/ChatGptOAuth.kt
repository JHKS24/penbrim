package kr.penlens.oauth

import java.io.Closeable
import java.io.InputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONObject
import kr.penlens.error.ErrorCode
import kr.penlens.error.line
import kr.penlens.error.Coded
import kr.penlens.error.ErrorLine
import kr.penlens.error.ErrorText
import kr.penlens.error.ErrorLog

private const val ISSUER = "https://auth.openai.com"
private const val RESOURCE = "https://api.openai.com/v1"
private const val DYNAMIC = "dynamic_agent_client"
private const val CALLBACK = "/auth/callback"
private const val PLAN = "chatgpt.tokens.use.direct"
private const val SCOPE = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
private val CLIENT = Regex("oaiapp_[A-Za-z0-9_-]{6,256}")
private val HOST = Regex("urn:uuid:[a-fA-F0-9-]{36}")
private val RANDOM = SecureRandom()
private fun random() = encode(ByteArray(32).also(RANDOM::nextBytes))
private fun encode(value: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(value)
private fun decode(value: String) = Base64.getUrlDecoder().decode(value)
private fun form(vararg pairs: Pair<String, String>) = pairs.joinToString("&") {
    URLEncoder.encode(it.first, "UTF-8") + "=" + URLEncoder.encode(it.second, "UTF-8")
}
private fun checkOAuth(condition: Boolean, code: ErrorCode) {
    if (!condition) throw ChatGptOAuthException(code.line())
}
private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
private fun token(value: String) = value.isNotBlank() && value.length <= 32768 && value.all { it.code in 33..126 }

class SignInHost(val hostId: String, val previous: ChatGptSession?)

fun signInHost(old: ChatGptSession?, switching: Boolean, stored: String,
               fresh: () -> String = { "urn:uuid:" + java.util.UUID.randomUUID() }): SignInHost {
    val previous = if (switching) null else old
    return SignInHost(previous?.hostId ?: stored.ifBlank(fresh), previous)
}

class ChatGptOAuthException(line: ErrorLine, val invalidGrant: Boolean = false) : Exception(line.korean), Coded {
    constructor(message: String, invalidGrant: Boolean = false) : this(ErrorText.app(message), invalidGrant)
    override val errorCode = line.code
    override val errorArguments = line.arguments
    override val errorSuffix = line.suffix
    override val errorForeign = line.foreign
}

class ChatGptSession internal constructor(
    val accessToken: String,
    internal val refreshToken: String,
    internal val idToken: String,
    val expiresAtMillis: Long,
    val clientId: String,
    val subject: String,
    val email: String?,
    val hostId: String,
    val scopes: Set<String>,
    val earliestRefreshAtMillis: Long? = null,
) {
    fun toJson(): String = JSONObject().put("access_token", accessToken)
        .put("refresh_token", refreshToken).put("id_token", idToken)
        .put("expires_at", expiresAtMillis).put("client_id", clientId).put("sub", subject)
        .put("email", email).put("host_id", hostId).put("scope", scopes.joinToString(" "))
        .put("earliest_refresh_at", earliestRefreshAtMillis).toString()

    override fun toString() = "ChatGptSession([redacted])"

    companion object {
        fun fromJson(value: String): ChatGptSession {
            try {
                val json = JSONObject(value)
                val session = ChatGptSession(json.getString("access_token"), json.getString("refresh_token"),
                    json.getString("id_token"), json.getLong("expires_at"), json.getString("client_id"),
                    json.getString("sub"), json.optString("email").ifBlank { null }, json.getString("host_id"),
                    scopes(json.getString("scope")), json.optLong("earliest_refresh_at").takeIf { it > 0 })
                checkOAuth(CLIENT.matches(session.clientId) && HOST.matches(session.hostId) &&
                    session.subject.isNotBlank() && token(session.accessToken) && token(session.refreshToken) &&
                    token(session.idToken) && PLAN in session.scopes && "resource.invoke" in session.scopes,
                    ErrorCode.CHT_543)
                return session
            } catch (_: Exception) { throw ChatGptOAuthException(ErrorCode.CHT_543.line()) }
        }
    }
}

private fun scopes(value: String) = value.split(Regex("\\s+")).filter(String::isNotBlank).toSet()

class ChatGptOAuth internal constructor(private val http: (String, String?) -> JSONObject) {
    constructor() : this({ path, body -> request(path, body) })
    companion object {
        @Volatile internal var sharedSession: ((ChatGptSession, Boolean) -> ChatGptSession?)? = null
        @Volatile internal var onRefreshed: ((ChatGptSession, ChatGptSession) -> Unit)? = null
    }

    fun start(hostId: String, previous: ChatGptSession? = null): Attempt {
        checkOAuth(HOST.matches(hostId) && (previous == null || previous.hostId == hostId),
            ErrorCode.CHT_564)
        return Attempt(hostId, previous)
    }

    inner class Attempt internal constructor(private val hostId: String, private val previous: ChatGptSession?) : Closeable {
        private val state = random()
        private val nonce = random()
        private val verifier = random()
        private val client = previous?.clientId ?: DYNAMIC
        private val consumed = AtomicBoolean()
        private val canceled = AtomicBoolean()
        private val startNanos = System.nanoTime()
        private val listener = ServerSocket().apply {
            try { bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8) }
            catch (e: Exception) { close(); throw e }
        }
        private val redirect = "http://127.0.0.1:${listener.localPort}$CALLBACK"
        val authorizationUrl: String = "$ISSUER/api/accounts/authorize?" + form("client_id" to client,
            "ext_agent_host_id" to hostId, "response_type" to "code", "redirect_uri" to redirect,
            "scope" to SCOPE, "resource" to RESOURCE, "state" to state, "nonce" to nonce,
            "code_challenge_method" to "S256",
            "code_challenge" to encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())),
            *(if (previous == null) arrayOf("agent_name_hint" to "Penbrim") else emptyArray()))

        override fun close() {
            canceled.set(true)
            listener.close()
        }

        fun complete(): ChatGptSession {
            checkOAuth(consumed.compareAndSet(false, true), ErrorCode.CHT_565)
            val callback = try { await() } finally { listener.close() }
            checkOAuth(!canceled.get(), ErrorCode.CHT_566)
            checkOAuth(!callback.containsKey("error"), ErrorCode.CHT_567)
            val issued = callback["client_id"] ?: previous?.clientId.orEmpty()
            val code = callback["code"].orEmpty()
            checkOAuth(CLIENT.matches(issued) && (previous == null || issued == previous.clientId) &&
                code.length <= 4096 && token(code), ErrorCode.CHT_568)
            val result = http("/api/accounts/oauth/token", form("grant_type" to "authorization_code",
                "client_id" to issued, "code" to code, "code_verifier" to verifier,
                "redirect_uri" to redirect, "resource" to RESOURCE))
            checkOAuth(!canceled.get(), ErrorCode.CHT_566)
            val now = System.currentTimeMillis()
            val idToken = result.optString("id_token")
            val identity = try { validateId(idToken, issued, nonce, http("/.well-known/jwks.json", null), now) }
                catch (_: Exception) { throw ChatGptOAuthException(ErrorCode.CHT_544.line()) }
            checkOAuth(previous == null || previous.subject == identity.first, ErrorCode.CHT_569)
            checkOAuth(!canceled.get(), ErrorCode.CHT_566)
            return session(result, issued, identity.first, identity.second, hostId, idToken, now)
        }

        private fun await(): Map<String, String> {
            try {
                while (!canceled.get()) {
                    val remaining = 300_000L - (System.nanoTime() - startNanos) / 1_000_000L
                    if (remaining <= 0) break
                    listener.soTimeout = remaining.coerceAtMost(1_000).toInt()
                    val connection = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
                    connection.use { sock ->
                        val accepted = try {
                            sock.soTimeout = 1_500
                            val input = sock.getInputStream().buffered()
                            val line = readLine(input, 8192) ?: return@use
                            val items = line.split(' ')
                            if (items.size != 3 || items[0] != "GET" || items[2] !in setOf("HTTP/1.0", "HTTP/1.1")) null
                            else callback(items[1], state)
                        } catch (_: Exception) { null }
                        try {
                            val html = if (accepted == null) "Invalid request." else if ("error" in accepted)
                                "Sign-in was not approved. Return to Penbrim." else "Return to Penbrim to finish sign-in."
                            val body = ("<!doctype html><meta charset=utf-8><title>Penbrim</title><p>" + html + "</p>").toByteArray()
                            sock.getOutputStream().apply {
                                write(("HTTP/1.1 ${if (accepted == null) "400 Bad Request" else "200 OK"}\r\n" +
                                    "Content-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
                                    "Content-Security-Policy: default-src 'none'\r\nX-Content-Type-Options: nosniff\r\n" +
                                    "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
                                write(body); flush()
                            }
                        } catch (e: Exception) { ErrorLog.swallowed(e, "ChatGptOAuth.callbackPage") }
                        if (accepted != null) return accepted
                    }
                }
            } catch (_: java.net.SocketException) {
                if (!canceled.get()) throw ChatGptOAuthException(ErrorCode.CHT_545.line())
            }
            throw ChatGptOAuthException((if (canceled.get()) ErrorCode.CHT_566 else ErrorCode.CHT_570).line())
        }
    }

    @Synchronized
    fun refresh(session: ChatGptSession): ChatGptSession {
        val hook = sharedSession
        val currentSession = if (hook == null) session else hook(session, false) ?: throw ChatGptOAuthException(ErrorCode.CHT_097.line())
        var used = currentSession
        val renewed = try { renew(currentSession) } catch (error: ChatGptOAuthException) {
            if (!error.invalidGrant) throw error
            val latest = sharedSession?.invoke(currentSession, true)
            if (latest == null || latest.refreshToken == currentSession.refreshToken || latest.subject != currentSession.subject)
                throw ChatGptOAuthException(ErrorCode.CHT_097.line())
            used = latest
            try { renew(latest) } catch (_: ChatGptOAuthException) { throw ChatGptOAuthException(ErrorCode.CHT_097.line()) }
        }
        onRefreshed?.invoke(used, renewed)
        return renewed
    }

    private fun renew(session: ChatGptSession): ChatGptSession {
        val current = System.currentTimeMillis()
        checkOAuth(session.earliestRefreshAtMillis?.let { current >= it } ?: true,
            ErrorCode.CHT_571)
        val result = http("/api/accounts/oauth/token", form("grant_type" to "refresh_token",
            "client_id" to session.clientId, "refresh_token" to session.refreshToken, "resource" to RESOURCE))
        return session(result, session.clientId, session.subject, session.email, session.hostId, session.idToken,
            System.currentTimeMillis())
    }

    fun revoke(session: ChatGptSession) {
        http("/api/accounts/oauth/revoke", form("token" to session.refreshToken,
            "token_type_hint" to "refresh_token", "client_id" to session.clientId))
    }
}

private fun session(json: JSONObject, client: String, subject: String, email: String?, host: String,
                    idToken: String, now: Long): ChatGptSession {
    val access = json.optString("access_token")
    val refresh = json.optString("refresh_token")
    val expiration = json.optLong("expires_in")
    val early = json.optLong("earliest_refresh_at").takeIf { it in 1..253402300799 }
    val permissions = scopes(json.optString("scope"))
    checkOAuth(token(access) && token(refresh) && expiration in 1..2_592_000 &&
        json.optString("token_type").equals("Bearer", true), ErrorCode.CHT_572)
    checkOAuth(PLAN in permissions && "resource.invoke" in permissions, ErrorCode.CHT_573)
    return ChatGptSession(access, refresh, idToken, now + expiration * 1000L, client, subject, email, host, permissions,
        early?.times(1000))
}

internal fun callback(target: String, state: String): Map<String, String>? {
    if (!target.startsWith("$CALLBACK?")) return null
    val uri = URI(target)
    if (uri.rawPath != CALLBACK || uri.rawFragment != null || uri.isAbsolute || uri.rawAuthority != null) return null
    val result = mutableMapOf<String, String>()
    for (item in uri.rawQuery.orEmpty().split('&')) {
        val fields = item.split('=', limit = 2)
        if (fields.size != 2) return null
        val name = URLDecoder.decode(fields[0], "UTF-8")
        if (result.put(name, URLDecoder.decode(fields[1], "UTF-8")) != null) return null
    }
    if (!same(result["state"].orEmpty(), state)) return null
    if (!result.containsKey("error") && result["code"].isNullOrEmpty()) return null
    return result
}

internal fun validateId(jwt: String, client: String, nonce: String, jwks: JSONObject, now: Long): Pair<String, String?> {
    require(token(jwt))
    val parts = jwt.split('.')
    require(parts.size == 3)
    val header = JSONObject(decode(parts[0]).toString(Charsets.UTF_8))
    require(header.optString("alg") == "RS256" && !header.has("crit"))
    val kid = header.getString("kid")
    require(kid.isNotBlank())
    val keys = jwks.getJSONArray("keys")
    val selected = (0 until keys.length()).mapNotNull { keys.optJSONObject(it) }.single {
        it.optString("kid") == kid && it.optString("kty") == "RSA" &&
            it.optString("use", "sig") == "sig" && it.optString("alg", "RS256") == "RS256"
    }
    val modulus = BigInteger(1, decode(selected.getString("n")))
    val exponent = BigInteger(1, decode(selected.getString("e")))
    require(modulus.bitLength() in 2048..8192 && exponent.bitLength() in 2..32)
    val pub = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent))
    require(Signature.getInstance("SHA256withRSA").apply {
        initVerify(pub); update((parts[0] + "." + parts[1]).toByteArray(Charsets.US_ASCII))
    }.verify(decode(parts[2])))
    val claims = JSONObject(decode(parts[1]).toString(Charsets.UTF_8))
    require(claims.optString("iss") == ISSUER && same(claims.optString("nonce"), nonce))
    val audiences = when (val aud = claims.get("aud")) {
        is String -> listOf(aud)
        is JSONArray -> (0 until aud.length()).map { aud.getString(it) }
        else -> emptyList()
    }
    require(client in audiences && (audiences.size == 1 || claims.optString("azp") == client))
    require(!claims.has("azp") || claims.optString("azp") == client)
    val nowSec = now / 1000
    require(claims.optLong("exp") > nowSec - 30 && claims.optLong("iat", nowSec) <= nowSec + 30 &&
        claims.optLong("nbf", nowSec) <= nowSec + 30)
    val subject = claims.getString("sub")
    require(subject.isNotBlank() && subject.length <= 1024)
    return subject to claims.optString("email").takeIf { claims.optBoolean("email_verified") && it.isNotBlank() }
}

private fun readLine(input: InputStream, max: Int): String? {
    val buf = StringBuilder()
    repeat(max) {
        when (val c = input.read()) {
            -1 -> return null
            '\n'.code -> return buf.toString().removeSuffix("\r")
            else -> { if (c !in 32..126 && c != '\r'.code) return null; buf.append(c.toChar()) }
        }
    }
    return null
}

private fun request(path: String, body: String?): JSONObject {
    val connection = URL(ISSUER + path).openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 15_000
        connection.readTimeout = 20_000
        connection.setRequestProperty("Accept", "application/json")
        if (body != null) {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val bytes = body.toByteArray()
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
        }
        val code = connection.responseCode
        if (code != 200) {
            val error = runCatching { connection.errorStream?.use { it.readNBytes(262144).toString(Charsets.UTF_8) }?.let(::JSONObject) }.getOrNull()
            throw ChatGptOAuthException(ErrorCode.CHT_057.line(code), code == 401 || error?.optString("error") == "invalid_grant")
        }
        if (path.endsWith("/revoke")) return JSONObject()
        return connection.inputStream.use { stream ->
            val buf = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            while (true) {
                val count = stream.read(chunk)
                if (count < 0) break
                checkOAuth(buf.size() + count <= 262144, ErrorCode.CHT_574)
                buf.write(chunk, 0, count)
            }
            JSONObject(buf.toString("UTF-8"))
        }
    } catch (e: ChatGptOAuthException) { throw e }
    catch (_: Exception) { throw ChatGptOAuthException(ErrorCode.CHT_546.line()) }
    finally { connection.disconnect() }
}
