package kr.penlens.provider

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class Credentials(context: Context) {
    private val context = context.applicationContext
    private val prefs = context.getSharedPreferences("penlens_connections_v1", Context.MODE_PRIVATE)
    init { AIConnections.install(this.context, this) }
    private fun store(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    @Synchronized private fun key(create: Boolean): SecretKey? {
        val saved = store().getKey(KEY_ALIAS, null) as? SecretKey
        if (saved != null || !create) return saved
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    fun secret(id: String): String? {
        val value = prefs.getString("secret.$id", null) ?: return null
        return runCatching {
            val iv = Base64.decode(value.substringBefore(':'), Base64.NO_WRAP)
            val bytes = Base64.decode(value.substringAfter(':'), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, checkNotNull(key(false)), GCMParameterSpec(128, iv))
            cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
            cipher.doFinal(bytes).toString(Charsets.UTF_8)
        }.getOrNull()
    }
    private fun encrypt(id: String, value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, checkNotNull(key(true)))
        cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
        val enc = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(enc, Base64.NO_WRAP)
    }
    fun setWebDav(config: kr.penlens.sync.WebDavConfig) {
        val password = encrypt("webdav.password", config.password)
        check(prefs.edit().putString("pref.webdav.url", config.collectionUrl).putString("pref.webdav.user", config.username)
            .putString("secret.webdav.password", password).commit())
    }
    fun setSecret(id: String, value: String) {
        if (secret(id) == value) return
        check(prefs.edit().putString("secret.$id", encrypt(id, value)).commit())
        AIConnections.changed(context, id)
    }
    fun forgetSecret(id: String) { check(prefs.edit().remove("secret.$id").commit()); AIConnections.changed(context, id) }
    fun value(id: String, default: String = ""): String = prefs.getString("pref.$id", default) ?: default
    fun setValue(id: String, value: String) {
        if (this.value(id) == value) return
        check(prefs.edit().putString("pref.$id", value).commit()); AIConnections.changed(context, id)
    }
    companion object { private const val KEY_ALIAS = "penlens.connections.aes.v1" }
}
