package com.restream.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Saves the password encrypted with a hardware-backed Android Keystore key (never plain text). */
object Vault {
    private const val ALIAS = "restream_vault"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return g.generateKey()
    }
    fun save(c: Context, email: String, password: String) {
        try {
            val ci = Cipher.getInstance("AES/GCM/NoPadding"); ci.init(Cipher.ENCRYPT_MODE, key())
            val ct = ci.doFinal(password.toByteArray())
            c.getSharedPreferences("rs", Context.MODE_PRIVATE).edit().putString("email", email)
                .putString("pw", Base64.encodeToString(ci.iv + ct, Base64.NO_WRAP)).apply()
        } catch (_: Exception) {}
    }
    fun email(c: Context): String = c.getSharedPreferences("rs", Context.MODE_PRIVATE).getString("email", "") ?: ""
    fun password(c: Context): String = try {
        val raw = Base64.decode(c.getSharedPreferences("rs", Context.MODE_PRIVATE).getString("pw", "") ?: "", Base64.NO_WRAP)
        if (raw.size < 13) "" else {
            val ci = Cipher.getInstance("AES/GCM/NoPadding")
            ci.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
            String(ci.doFinal(raw.copyOfRange(12, raw.size)))
        }
    } catch (_: Exception) { "" }
    fun forget(c: Context) { c.getSharedPreferences("rs", Context.MODE_PRIVATE).edit().remove("email").remove("pw").apply() }
}
