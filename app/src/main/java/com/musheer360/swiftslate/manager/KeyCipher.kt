package com.musheer360.swiftslate.manager

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Pure helper coordinating Keystore alias creation/verification with fallback when
 * `setUnlockedDeviceRequired(true)` fails on devices without a secure lock screen or with
 * OEM Keystore2 quirks (issue #201).
 *
 * Existing aliases that protect stored ciphertext are never verified or deleted here:
 * initialization may run while the device is locked, and throwing away a live key would
 * permanently destroy stored API keys.
 */
internal fun initKeyWithFallback(
    hasExistingKey: Boolean,
    hasStoredKeys: Boolean,
    shouldRequireUnlocked: Boolean,
    tryCreateAndVerify: (requireUnlocked: Boolean) -> Unit,
    tryVerifyExisting: () -> Unit,
    deleteAlias: () -> Unit
): Boolean {
    if (!hasExistingKey) {
        if (shouldRequireUnlocked) {
            try {
                tryCreateAndVerify(true)
                return true
            } catch (_: Exception) {
                runCatching { deleteAlias() }
            }
        }
        return try {
            tryCreateAndVerify(false)
            true
        } catch (_: Exception) {
            false
        }
    }

    if (hasStoredKeys) {
        return true
    }

    return try {
        tryVerifyExisting()
        true
    } catch (_: Exception) {
        runCatching { deleteAlias() }
        try {
            tryCreateAndVerify(false)
            true
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * Encrypt/decrypt seam for the stored API-key blob.
 *
 * Extracted from [KeyManager] so its storage, caching and rotation logic can actually be tested:
 * AndroidKeyStore's AES-GCM provider is HAL-backed and not implemented under Robolectric, so 11
 * of KeyManagerTest's 17 cases used to end in an `Assume` skip. The suite reported green while
 * the security-critical path was never exercised.
 */
internal interface KeyCipher {
    /** False when the backing key could not be created or loaded. */
    val available: Boolean

    /** @throws Exception when the key is unavailable or encryption fails. */
    fun encrypt(plainText: String): String

    /** Null when [encrypted] is not decryptable: wrong key, corrupt, or not this format. */
    fun decrypt(encrypted: String): String?
}

/** AES-256-GCM through a non-exportable AndroidKeyStore key. */
internal class AndroidKeystoreCipher(
    context: Context? = null,
    hasStoredKeys: () -> Boolean = { true }
) : KeyCipher {

    private companion object {
        const val KEY_ALIAS = "typeslate_secure_key"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        /**
         * Separates the base64 IV from the base64 ciphertext. Safe because base64 (NO_WRAP)
         * emits only A-Za-z0-9+/= — see [KeyManager] for why detecting the *legacy* plaintext
         * format by the absence of this character was not safe.
         */
        const val IV_SEPARATOR = "]"
    }

    /** Resolved once: this used to reload the whole KeyStore on every encrypt and decrypt. */
    @Volatile
    private var cachedSecretKey: SecretKey? = null

    override var available: Boolean = true
        private set

    init {
        available = try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)
            val isDeviceSecure = try {
                (context?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isDeviceSecure ?: false
            } catch (_: Exception) {
                false
            }
            val shouldRequireUnlocked =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && isDeviceSecure
            val hasExistingKey = keyStore.containsAlias(KEY_ALIAS)
            initKeyWithFallback(
                hasExistingKey = hasExistingKey,
                hasStoredKeys = if (hasExistingKey) hasStoredKeys() else false,
                shouldRequireUnlocked = shouldRequireUnlocked,
                tryCreateAndVerify = { requireUnlocked ->
                    try {
                        cachedSecretKey = null
                        generateKey(requireUnlocked)
                        verifyEncryptInit()
                    } catch (e: Exception) {
                        android.util.Log.w("KeyCipher", "Key init failed (requireUnlocked=$requireUnlocked)", e)
                        throw e
                    }
                },
                tryVerifyExisting = {
                    try {
                        verifyEncryptInit()
                    } catch (e: Exception) {
                        android.util.Log.w("KeyCipher", "Existing unused key failed verification", e)
                        throw e
                    }
                },
                deleteAlias = {
                    cachedSecretKey = null
                    if (keyStore.containsAlias(KEY_ALIAS)) {
                        keyStore.deleteEntry(KEY_ALIAS)
                    }
                }
            )
        } catch (e: Exception) {
            android.util.Log.e("KeyCipher", "Keystore init failed", e)
            false
        }
    }

    private fun generateKey(requireUnlocked: Boolean) {
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .apply {
                    // Keys are only ever needed while the user is actively typing, so
                    // requiring an unlocked device costs nothing and stops the stored
                    // API keys from being decryptable on a locked device.
                    //
                    // Gated to Android 15+ (issue #141) and verified with a fallback when
                    // generation or Cipher.init fails (issue #201) — e.g. devices without
                    // a secure lock screen or with OEM Keystore2 quirks.
                    if (requireUnlocked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                        setUnlockedDeviceRequired(true)
                    }
                }
                .build()
        )
        keyGenerator.generateKey()
    }

    private fun verifyEncryptInit() {
        val key = secretKey() ?: throw IllegalStateException("Keystore key unavailable")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
    }

    private fun secretKey(): SecretKey? {
        cachedSecretKey?.let { return it }
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.also { cachedSecretKey = it }
        } catch (e: Exception) {
            android.util.Log.e("KeyCipher", "Failed to get secret key", e)
            null
        }
    }

    override fun encrypt(plainText: String): String {
        val key = secretKey() ?: throw IllegalStateException("Keystore unavailable")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val body = Base64.encodeToString(
            cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8)), Base64.NO_WRAP)
        return "$iv$IV_SEPARATOR$body"
    }

    override fun decrypt(encrypted: String): String? {
        val parts = encrypted.split(IV_SEPARATOR)
        if (parts.size != 2) return null
        return try {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val body = Base64.decode(parts[1], Base64.NO_WRAP)
            val key = secretKey() ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(body), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}
