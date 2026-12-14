package dk.sefblood.qbremote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Paired PC + credentials. Password is AES-GCM encrypted with a key that never leaves the Android Keystore. */
class Store(ctx: Context) {
    private val sp = ctx.getSharedPreferences("qbremote", Context.MODE_PRIVATE)

    var baseUrl: String?
        get() = sp.getString("base", null)
        set(v) { sp.edit().putString("base", v).apply() }

    val lastHost: String? get() = baseUrl?.substringAfter("://")?.substringBefore(':')

    val user: String? get() = sp.getString("user", null)

    fun saveCreds(user: String, pass: String) {
        sp.edit().putString("user", user).putString("pass", encrypt(pass)).apply()
    }

    fun password(): String? = sp.getString("pass", null)?.let { runCatching { decrypt(it) }.getOrNull() }

    /** Forgets the paired PC and its login; keeps app settings. */
    fun forget() { sp.edit().remove("base").remove("user").remove("pass").apply() }

    var savePath: String
        get() = sp.getString("savePath", "") ?: ""
        set(v) { sp.edit().putString("savePath", v.trim()).apply() }

    fun flag(k: String, def: Boolean) = sp.getBoolean(k, def)
    fun setFlag(k: String, v: Boolean) { sp.edit().putBoolean(k, v).apply() }

    var tmdbKey: String
        get() = sp.getString("tmdb", null)?.let { runCatching { decrypt(it) }.getOrNull() } ?: ""
        set(v) { sp.edit().apply { if (v.isBlank()) remove("tmdb") else putString("tmdb", encrypt(v.trim())) }.apply() }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(plain.toByteArray())
        return Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    private fun decrypt(s: String): String {
        val (iv, ct) = s.split(':').map { Base64.decode(it, Base64.NO_WRAP) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        return String(c.doFinal(ct))
    }

    private companion object { const val ALIAS = "qbremote_creds" }
}
