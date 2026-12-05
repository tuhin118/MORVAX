package com.tuhin118.morvax.core.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableEntryException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class VaultKeyStatus {
    PRESENT,
    MISSING,
    CORRUPTED,
    TEMPORARY_UNAVAILABLE,
    STORAGE_UNCERTAIN
}

enum class VaultError {
    INVALID_INPUT,
    VAULT_KEY_CORRUPTED,
    VAULT_KEY_UNRECOVERABLE,
    VAULT_TEMPORARY_UNAVAILABLE,
    STORAGE_COMMIT_FAILED,
    STORAGE_STATE_UNCERTAIN,
    CRYPTO_OPERATION_FAILED
}

sealed interface VaultSaveResult {
    data object Success : VaultSaveResult
    data class Failure(
        val error: VaultError,
        val previousKeyPreserved: Boolean,
        val userMessage: String
    ) : VaultSaveResult
}

sealed interface VaultRetrieveResult {
    /**
     * Contains the decrypted credential strictly for ephemeral runtime HTTP header usage
     * (e.g., `x-goog-api-key`). Caller must NEVER store this value in UI state, SQLite,
     * conversation history, error messages, or logs.
     */
    data class Success(val apiKey: String) : VaultRetrieveResult
    data object Missing : VaultRetrieveResult
    data class Failure(
        val error: VaultError,
        val entryCleared: Boolean,
        val userMessage: String
    ) : VaultRetrieveResult
}

sealed interface VaultClearResult {
    data object Success : VaultClearResult
    data class Failure(
        val error: VaultError,
        val userMessage: String
    ) : VaultClearResult
}

class ApiKeyVault(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(VAULT_PREFS_NAME, Context.MODE_PRIVATE)
    private val vaultMutex = Mutex()

    suspend fun saveGeminiApiKey(rawApiKey: String): VaultSaveResult {
        return saveApiKey(slotKey = SLOT_GEMINI, rawApiKey = rawApiKey)
    }

    suspend fun retrieveGeminiApiKey(): VaultRetrieveResult {
        return retrieveApiKey(slotKey = SLOT_GEMINI)
    }

    suspend fun hasGeminiApiKey(): Boolean {
        return getGeminiKeyStatus() == VaultKeyStatus.PRESENT
    }

    suspend fun getGeminiKeyStatus(): VaultKeyStatus {
        return getKeyStatus(slotKey = SLOT_GEMINI)
    }

    suspend fun clearGeminiApiKey(): VaultClearResult {
        return clearApiKey(slotKey = SLOT_GEMINI)
    }

    suspend fun saveApiKey(slotKey: String, rawApiKey: String): VaultSaveResult =
        withContext(Dispatchers.IO) {
            vaultMutex.withLock {
                val normalized = rawApiKey.trim()
                if (!isValidCredentialFormat(normalized)) {
                    return@withLock VaultSaveResult.Failure(
                        error = VaultError.INVALID_INPUT,
                        previousKeyPreserved = true,
                        userMessage = "API Key ফরম্যাট সঠিক নয় বা ফাঁকা রয়েছে।"
                    )
                }

                // Encrypt completely in memory before touching SharedPreferences so an existing
                // valid credential is never disturbed if encryption or Keystore fails.
                val encryptedPayload = when (val enc = encryptPayload(slotKey, normalized)) {
                    is EncryptOutcome.Success -> enc.serializedPayload
                    is EncryptOutcome.Failure -> {
                        return@withLock VaultSaveResult.Failure(
                            error = enc.error,
                            previousKeyPreserved = true,
                            userMessage = enc.userMessage
                        )
                    }
                }

                val previousEntry = prefs.getString(slotKey, null)
                val committed = try {
                    prefs.edit().putString(slotKey, encryptedPayload).commit()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false
                }

                if (committed) {
                    return@withLock VaultSaveResult.Success
                }

                // commit() failed: SharedPreferences in-memory map may now differ from disk.
                // Attempt rollback to the prior serialized value so memory and disk stay aligned.
                val rolledBack = rollbackEntry(slotKey, previousEntry)
                if (rolledBack) {
                    VaultSaveResult.Failure(
                        error = VaultError.STORAGE_COMMIT_FAILED,
                        previousKeyPreserved = true,
                        userMessage = "API Key ডিস্কে সংরক্ষণ করা যায়নি; পূর্বের অবস্থান অক্ষত রাখা হয়েছে।"
                    )
                } else {
                    VaultSaveResult.Failure(
                        error = VaultError.STORAGE_STATE_UNCERTAIN,
                        previousKeyPreserved = false,
                        userMessage = "স্টোরেজ সেভ ও রোলব্যাক উভয়ই ব্যর্থ হয়েছে; স্টোরেজ অবস্থা অনিশ্চিত।"
                    )
                }
            }
        }

    suspend fun retrieveApiKey(slotKey: String): VaultRetrieveResult =
        withContext(Dispatchers.IO) {
            vaultMutex.withLock {
                val stored = try {
                    prefs.getString(slotKey, null)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    return@withLock VaultRetrieveResult.Failure(
                        error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                        entryCleared = false,
                        userMessage = "এনক্রিপ্টেড ভল্ট পড়া সম্ভব হয়নি।"
                    )
                }

                if (stored.isNullOrEmpty()) {
                    return@withLock VaultRetrieveResult.Missing
                }

                val decoded = decodeSerializedPayload(stored)
                if (decoded == null) {
                    val cleared = safeRemoveCorruptedEntry(slotKey)
                    return@withLock VaultRetrieveResult.Failure(
                        error = VaultError.VAULT_KEY_CORRUPTED,
                        entryCleared = cleared,
                        userMessage = "সংরক্ষিত API Key ডেটা নষ্ট হয়েছে; দয়া করে পুনরায় Key সংরক্ষণ করুন।"
                    )
                }

                decryptPayload(slotKey, decoded.iv, decoded.cipherText)
            }
        }

    suspend fun getKeyStatus(slotKey: String): VaultKeyStatus =
        withContext(Dispatchers.IO) {
            vaultMutex.withLock {
                val stored = try {
                    prefs.getString(slotKey, null)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    return@withLock VaultKeyStatus.TEMPORARY_UNAVAILABLE
                }

                if (stored.isNullOrEmpty()) {
                    return@withLock VaultKeyStatus.MISSING
                }

                if (decodeSerializedPayload(stored) == null) {
                    return@withLock VaultKeyStatus.CORRUPTED
                }

                try {
                    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                    if (!keyStore.containsAlias(MASTER_KEY_ALIAS)) {
                        return@withLock VaultKeyStatus.CORRUPTED
                    }
                    VaultKeyStatus.PRESENT
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: KeyStoreException) {
                    VaultKeyStatus.TEMPORARY_UNAVAILABLE
                } catch (_: ProviderException) {
                    VaultKeyStatus.TEMPORARY_UNAVAILABLE
                } catch (_: Throwable) {
                    VaultKeyStatus.TEMPORARY_UNAVAILABLE
                }
            }
        }

    suspend fun clearApiKey(slotKey: String): VaultClearResult =
        withContext(Dispatchers.IO) {
            vaultMutex.withLock {
                val previousEntry = try {
                    prefs.getString(slotKey, null)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    return@withLock VaultClearResult.Failure(
                        error = VaultError.STORAGE_STATE_UNCERTAIN,
                        userMessage = "স্টোরেজ অবস্থা পড়া যায়নি।"
                    )
                }

                if (previousEntry == null) {
                    return@withLock VaultClearResult.Success
                }

                val committed = try {
                    prefs.edit().remove(slotKey).commit()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false
                }

                if (committed) {
                    return@withLock VaultClearResult.Success
                }

                val rolledBack = rollbackEntry(slotKey, previousEntry)
                if (rolledBack) {
                    VaultClearResult.Failure(
                        error = VaultError.STORAGE_COMMIT_FAILED,
                        userMessage = "API Key ডিস্ক থেকে মুছে ফেলা যায়নি; পূর্বের Key অক্ষত রয়েছে।"
                    )
                } else {
                    VaultClearResult.Failure(
                        error = VaultError.STORAGE_STATE_UNCERTAIN,
                        userMessage = "API Key মোছা ও রোলব্যাক উভয়ই ব্যর্থ হয়েছে; স্টোরেজ অবস্থা অনিশ্চিত।"
                    )
                }
            }
        }

    private fun encryptPayload(slotKey: String, plaintextKey: String): EncryptOutcome {
        return try {
            val secretKey = getOrCreateMasterKey(allowRegenerateIfUnrecoverable = true)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            if (iv == null || iv.size != GCM_IV_LENGTH_BYTES) {
                return EncryptOutcome.Failure(
                    error = VaultError.CRYPTO_OPERATION_FAILED,
                    userMessage = "নিরাপদ IV তৈরি ব্যর্থ হয়েছে; API Key সংরক্ষণ করা যায়নি।"
                )
            }
            cipher.updateAAD(slotKey.toByteArray(Charsets.UTF_8))
            val cipherText = cipher.doFinal(plaintextKey.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + cipherText.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(cipherText, 0, combined, iv.size, cipherText.size)
            val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
            EncryptOutcome.Success(SERIALIZED_PREFIX + encoded)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: KeyPermanentlyInvalidatedException) {
            safeDeleteMasterKeyAlias()
            EncryptOutcome.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                userMessage = "ডিভাইস সিকিউরিটি পরিবর্তনের কারণে কী অকার্যকর হয়েছে; আবার চেষ্টা করুন।"
            )
        } catch (_: UnrecoverableKeyException) {
            safeDeleteMasterKeyAlias()
            EncryptOutcome.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                userMessage = "Keystore মাস্টার কী অকার্যকর হয়েছে; পুনরায় সেভ করুন।"
            )
        } catch (_: UnrecoverableEntryException) {
            safeDeleteMasterKeyAlias()
            EncryptOutcome.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                userMessage = "Keystore এন্ট্রি অকার্যকর হয়েছে; পুনরায় সেভ করুন।"
            )
        } catch (_: InvalidKeyException) {
            EncryptOutcome.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                userMessage = "এনক্রিপশন কী ব্যবহারযোগ্য নয়; API Key সংরক্ষণ করা যায়নি।"
            )
        } catch (_: KeyStoreException) {
            EncryptOutcome.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "Android Keystore সাময়িকভাবে অনুপলব্ধ; পরে আবার চেষ্টা করুন।"
            )
        } catch (_: ProviderException) {
            EncryptOutcome.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "সিকিউরিটি প্রোভাইডার সাময়িকভাবে ব্যস্ত; পরে আবার চেষ্টা করুন।"
            )
        } catch (_: GeneralSecurityException) {
            EncryptOutcome.Failure(
                error = VaultError.CRYPTO_OPERATION_FAILED,
                userMessage = "API Key এনক্রিপ্ট করা যায়নি।"
            )
        } catch (_: Throwable) {
            EncryptOutcome.Failure(
                error = VaultError.CRYPTO_OPERATION_FAILED,
                userMessage = "API Key সংরক্ষণে অপ্রত্যাশিত ত্রুটি ঘটেছে।"
            )
        }
    }

    private fun decryptPayload(
        slotKey: String,
        iv: ByteArray,
        cipherText: ByteArray
    ): VaultRetrieveResult {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val key = keyStore.getKey(MASTER_KEY_ALIAS, null) as? SecretKey
            if (key == null) {
                val cleared = safeRemoveCorruptedEntry(slotKey)
                return VaultRetrieveResult.Failure(
                    error = VaultError.VAULT_KEY_UNRECOVERABLE,
                    entryCleared = cleared,
                    userMessage = "ভল্ট মাস্টার কী পাওয়া যায়নি; দয়া করে পুনরায় API Key সংরক্ষণ করুন।"
                )
            }

            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
            cipher.init(Cipher.DECRYPT_MODE, key, spec)
            cipher.updateAAD(slotKey.toByteArray(Charsets.UTF_8))
            val plainBytes = cipher.doFinal(cipherText)
            val decrypted = String(plainBytes, Charsets.UTF_8)
            plainBytes.fill(0)

            if (!isValidCredentialFormat(decrypted)) {
                val cleared = safeRemoveCorruptedEntry(slotKey)
                return VaultRetrieveResult.Failure(
                    error = VaultError.VAULT_KEY_CORRUPTED,
                    entryCleared = cleared,
                    userMessage = "সংরক্ষিত API Key বৈধ নয়; দয়া করে পুনরায় সংরক্ষণ করুন।"
                )
            }
            VaultRetrieveResult.Success(decrypted)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: AEADBadTagException) {
            val cleared = safeRemoveCorruptedEntry(slotKey)
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_KEY_CORRUPTED,
                entryCleared = cleared,
                userMessage = "সংরক্ষিত API Key ডেটা নষ্ট হয়েছে (AEAD mismatch); পুনরায় Key সংরক্ষণ করুন।"
            )
        } catch (_: KeyPermanentlyInvalidatedException) {
            val cleared = safeRemoveCorruptedEntry(slotKey)
            safeDeleteMasterKeyAlias()
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                entryCleared = cleared,
                userMessage = "ডিভাইস লক বা সিকিউরিটি পরিবর্তনে কী স্থায়ীভাবে অকার্যকর হয়েছে; পুনরায় Key সংরক্ষণ করুন।"
            )
        } catch (_: UnrecoverableKeyException) {
            val cleared = safeRemoveCorruptedEntry(slotKey)
            safeDeleteMasterKeyAlias()
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                entryCleared = cleared,
                userMessage = "সংরক্ষিত কী পুনরুদ্ধারযোগ্য নয়; দয়া করে পুনরায় API Key সংরক্ষণ করুন।"
            )
        } catch (_: UnrecoverableEntryException) {
            val cleared = safeRemoveCorruptedEntry(slotKey)
            safeDeleteMasterKeyAlias()
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                entryCleared = cleared,
                userMessage = "সংরক্ষিত কী এন্ট্রি পুনরুদ্ধারযোগ্য নয়; পুনরায় API Key সংরক্ষণ করুন।"
            )
        } catch (_: InvalidKeyException) {
            val cleared = safeRemoveCorruptedEntry(slotKey)
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                entryCleared = cleared,
                userMessage = "Keystore কী অকার্যকর হয়েছে; দয়া করে পুনরায় API Key সংরক্ষণ করুন।"
            )
        } catch (_: BadPaddingException) {
            val cleared = safeRemoveCorruptedEntry(slotKey)
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_KEY_CORRUPTED,
                entryCleared = cleared,
                userMessage = "সংরক্ষিত API Key ডিক্রিপ্ট করা যায়নি; পুনরায় Key সংরক্ষণ করুন।"
            )
        } catch (_: KeyStoreException) {
            // Temporary/provider keystore error: preserve stored encrypted entry.
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                entryCleared = false,
                userMessage = "Android Keystore সাময়িকভাবে অনুপলব্ধ; সংরক্ষিত Key অক্ষত আছে, পরে চেষ্টা করুন।"
            )
        } catch (_: ProviderException) {
            // Temporary provider failure: preserve stored encrypted entry.
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                entryCleared = false,
                userMessage = "সিকিউরিটি প্রোভাইডার সাময়িকভাবে ব্যস্ত; সংরক্ষিত Key অক্ষত আছে।"
            )
        } catch (_: GeneralSecurityException) {
            VaultRetrieveResult.Failure(
                error = VaultError.CRYPTO_OPERATION_FAILED,
                entryCleared = false,
                userMessage = "API Key ডিক্রিপশনে নিরাপত্তা ত্রুটি ঘটেছে।"
            )
        } catch (_: Throwable) {
            VaultRetrieveResult.Failure(
                error = VaultError.CRYPTO_OPERATION_FAILED,
                entryCleared = false,
                userMessage = "API Key পড়ার সময় অপ্রত্যাশিত ত্রুটি ঘটেছে।"
            )
        }
    }

    private fun getOrCreateMasterKey(allowRegenerateIfUnrecoverable: Boolean): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(MASTER_KEY_ALIAS)) {
            try {
                val existing = keyStore.getKey(MASTER_KEY_ALIAS, null) as? SecretKey
                if (existing != null) {
                    return existing
                }
            } catch (e: UnrecoverableKeyException) {
                if (!allowRegenerateIfUnrecoverable) throw e
                safeDeleteMasterKeyAlias()
            } catch (e: UnrecoverableEntryException) {
                if (!allowRegenerateIfUnrecoverable) throw e
                safeDeleteMasterKeyAlias()
            } catch (e: KeyPermanentlyInvalidatedException) {
                if (!allowRegenerateIfUnrecoverable) throw e
                safeDeleteMasterKeyAlias()
            }
        }

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            MASTER_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(AES_KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()

        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun rollbackEntry(slotKey: String, previousEntry: String?): Boolean {
        return try {
            val editor = prefs.edit()
            if (previousEntry != null) {
                editor.putString(slotKey, previousEntry)
            } else {
                editor.remove(slotKey)
            }
            editor.commit()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    private fun safeRemoveCorruptedEntry(slotKey: String): Boolean {
        return try {
            prefs.edit().remove(slotKey).commit()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    private fun safeDeleteMasterKeyAlias() {
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(MASTER_KEY_ALIAS)) {
                keyStore.deleteEntry(MASTER_KEY_ALIAS)
            }
        } catch (_: Throwable) {
            // Best-effort cleanup without crashing.
        }
    }

    private fun decodeSerializedPayload(serialized: String): DecodedPayload? {
        if (!serialized.startsWith(SERIALIZED_PREFIX)) return null
        val base64Part = serialized.removePrefix(SERIALIZED_PREFIX)
        if (base64Part.isEmpty()) return null

        val rawBytes = try {
            Base64.decode(base64Part, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return null
        }

        if (rawBytes.size <= GCM_IV_LENGTH_BYTES + MIN_GCM_TAG_BYTES) {
            return null
        }

        val iv = rawBytes.copyOfRange(0, GCM_IV_LENGTH_BYTES)
        val cipherText = rawBytes.copyOfRange(GCM_IV_LENGTH_BYTES, rawBytes.size)
        return DecodedPayload(iv = iv, cipherText = cipherText)
    }

    private fun isValidCredentialFormat(key: String): Boolean {
        if (key.isEmpty() || key.length > MAX_KEY_LENGTH) return false
        for (ch in key) {
            if (ch <= '\u0020' || ch == '\u007F') {
                return false
            }
        }
        return true
    }

    private data class DecodedPayload(
        val iv: ByteArray,
        val cipherText: ByteArray
    )

    private sealed interface EncryptOutcome {
        data class Success(val serializedPayload: String) : EncryptOutcome
        data class Failure(
            val error: VaultError,
            val userMessage: String
        ) : EncryptOutcome
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val MASTER_KEY_ALIAS = "morvax_api_key_master_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val AES_KEY_SIZE_BITS = 256
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val MIN_GCM_TAG_BYTES = 16

        private const val VAULT_PREFS_NAME = "morvax_secure_vault"
        private const val SERIALIZED_PREFIX = "v1:"
        private const val MAX_KEY_LENGTH = 512

        const val SLOT_GEMINI = "provider_key_gemini"
    }
}
