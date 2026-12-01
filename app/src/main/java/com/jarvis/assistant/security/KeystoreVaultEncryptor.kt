package com.jarvis.assistant.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * ZARA AI v5.8 — Hardware Keystore-Backed Vault Encryptor
 * Provides AES-256-GCM authenticated encryption for Personal Memory Vault and confidential user preferences.
 */
object KeystoreVaultEncryptor {

    private const val TAG = "KeystoreVaultEncryptor"
    private const val KEY_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "zara_memory_vault_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_LENGTH = 128

    init {
        ensureKeyExists()
    }

    private fun ensureKeyExists() {
        try {
            val keyStore = KeyStore.getInstance(KEY_PROVIDER).apply { load(null) }
            if (!keyStore.containsAlias(KEY_ALIAS)) {
                val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEY_PROVIDER)
                val keyGenParameterSpec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
                keyGenerator.init(keyGenParameterSpec)
                keyGenerator.generateKey()
                Log.i(TAG, "Initialized new 256-bit AES Keystore key for ZARA Memory Vault")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing Keystore key: ${e.message}", e)
        }
    }

    private fun getSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEY_PROVIDER).apply { load(null) }
        return keyStore.getKey(KEY_ALIAS, null) as SecretKey
    }

    /**
     * Encrypts plaintext string using AES-256-GCM.
     * Returns Base64-encoded string formatted as IV:Ciphertext.
     */
    fun encrypt(plainText: String): String {
        if (plainText.isBlank()) return plainText
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getSecretKey())
            val iv = cipher.iv
            val cipherText = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))

            val combined = ByteArray(iv.size + cipherText.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(cipherText, 0, combined, iv.size, cipherText.size)

            "ENC:" + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.e(TAG, "Encryption failed: ${e.message}", e)
            plainText
        }
    }

    /**
     * Decrypts Base64-encoded IV:Ciphertext string.
     */
    fun decrypt(encryptedText: String): String {
        if (!encryptedText.startsWith("ENC:")) return encryptedText
        return try {
            val rawBase64 = encryptedText.removePrefix("ENC:")
            val combined = Base64.decode(rawBase64, Base64.NO_WRAP)
            if (combined.size < GCM_IV_LENGTH) return encryptedText

            val iv = ByteArray(GCM_IV_LENGTH)
            val cipherText = ByteArray(combined.size - GCM_IV_LENGTH)
            System.arraycopy(combined, 0, iv, 0, GCM_IV_LENGTH)
            System.arraycopy(combined, GCM_IV_LENGTH, cipherText, 0, cipherText.size)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_LENGTH, iv)
            cipher.init(Cipher.DECRYPT_MODE, getSecretKey(), spec)

            val decrypted = cipher.doFinal(cipherText)
            String(decrypted, Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "Decryption failed: ${e.message}", e)
            encryptedText
        }
    }

    /**
     * Checks if a key/value contains forbidden secrets (OTPs, PINs, Passwords).
     */
    fun isSensitiveSecret(key: String, value: String): Boolean {
        val combined = "$key $value".lowercase()
        return combined.contains("otp") ||
                combined.contains("upi pin") ||
                combined.contains("atm pin") ||
                combined.contains("password") ||
                combined.contains("cvv") ||
                combined.contains("secret code") ||
                combined.contains("auth token")
    }
}
