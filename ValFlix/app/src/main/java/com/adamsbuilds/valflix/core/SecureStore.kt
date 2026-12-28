package com.adamsbuilds.valflix.core

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts sign-in tokens, passwords and API keys before they're saved. The AES key lives in
 * the Android Keystore (hardware-backed on most devices) and never leaves it, so the saved
 * settings file on its own is useless to anyone who copies it.
 */
object SecureStore {
    private const val PREFIX = "enc1:"
    private const val ALIAS = "valflix_secrets"
    private const val TRANSFORM = "AES/GCM/NoPadding"

    /** Settings keys that hold secrets. */
    private val secretKey = Regex("""^(trakt|simkl|punchplay|wetrakr|rd|pm|ad|tb|oc|mdblist|opensubtitles|easynews|nzb\d+|plex|server\.[a-z0-9]+)\.(token|refresh|secret|key|pass)$""")
    fun isSecret(key: String) = key == "api.tmdb" || secretKey.matches(key)

    fun isEncrypted(value: String) = value.startsWith(PREFIX)

    private fun key(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generateKey()
        }
    }.getOrNull()

    /** The encrypted form, or null if this device can't encrypt (then the value is kept as it was). */
    fun encrypt(plain: String): String? = runCatching {
        val k = key() ?: return null
        val c = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, k) }
        val out = c.iv + c.doFinal(plain.toByteArray(Charsets.UTF_8))
        PREFIX + Base64.encodeToString(out, Base64.NO_WRAP)
    }.getOrNull()

    /** The plain value, or null when it can't be read (the account then just needs linking again). */
    fun decrypt(stored: String): String? = runCatching {
        if (!isEncrypted(stored)) return stored
        val k = key() ?: return null
        val raw = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
        val c = Cipher.getInstance(TRANSFORM).apply { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, raw, 0, 12)) }
        String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }.getOrNull()
}
