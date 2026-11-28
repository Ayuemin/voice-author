package io.github.ayuemin.voiceauthor

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecretStore(context: Context) {
    private val preferences = context.getSharedPreferences("secrets", Context.MODE_PRIVATE)
    private val alias = context.packageName + ".correction-api-key"
    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create) { "Ключ Android Keystore недоступен" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        }.generateKey()
    }
    fun put(value: String) {
        require(value.length <= 4096)
        if (value.isEmpty()) { check(preferences.edit().remove("encrypted").commit()); return }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(true)) }
        val data = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val payload = "1:" + Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(data, Base64.NO_WRAP)
        check(preferences.edit().putString("encrypted", payload).commit()) { "Ключ не сохранён" }
    }
    fun get(): String {
        val payload = preferences.getString("encrypted", null) ?: return ""
        val fields = payload.split(':')
        require(fields.size == 3 && fields[0] == "1")
        val iv = Base64.decode(fields[1], Base64.NO_WRAP)
        require(iv.size == 12)
        val encrypted = Base64.decode(fields[2], Base64.NO_WRAP)
        require(encrypted.size <= 8192)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, iv)) }
        return cipher.doFinal(encrypted).toString(Charsets.UTF_8)
    }
}
