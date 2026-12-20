package com.tuhin118.morvax.core.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import com.tuhin118.morvax.ai.model.ApiKeySlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableEntryException
import java.security.UnrecoverableKeyException
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class VaultKeyStatus {
    PRESENT,
    MISSING,
    CORRUPTED,
    UNRECOVERABLE,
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
     * Contains the decrypted credential strictly for ephemeral runtime HTTP header usage.
     * Caller must NEVER store this value in UI state, SQLite, conversation history,
     * error messages, or logs.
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

    suspend fun saveProviderKey(
        providerId: String,
        slot: ApiKeySlot,
        rawApiKey: String
    ): VaultSaveResult {
        val slotKey = resolveSlotKey(providerId, slot)
            ?: return VaultSaveResult.Failure(
                error = VaultError.INVALID_INPUT,
                previousKeyPreserved = true,
                userMessage = "Invalid provider identifier."
            )
        return saveApiKey(slotKey = slotKey, rawApiKey = rawApiKey)
    }

    suspend fun retrieveProviderKey(
        providerId: String,
        slot: ApiKeySlot
    ): VaultRetrieveResult {
        val slotKey = resolveSlotKey(providerId, slot)
            ?: return VaultRetrieveResult.Failure(
                error = VaultError.INVALID_INPUT,
                entryCleared = false,
                userMessage = "Invalid provider identifier."
            )
        return retrieveApiKey(slotKey = slotKey)
    }

    suspend fun getProviderKeyStatus(
        providerId: String,
        slot: ApiKeySlot
    ): VaultKeyStatus {
        val slotKey = resolveSlotKey(providerId, slot) ?: return VaultKeyStatus.MISSING
        return getKeyStatus(slotKey = slotKey)
    }

    suspend fun getAllProviderKeyStatuses(
        providerId: String
    ): Map<ApiKeySlot, VaultKeyStatus> = withContext(Dispatchers.IO) {
        vaultMutex.withLock {
            val result = linkedMapOf<ApiKeySlot, VaultKeyStatus>()
            for (slot in ApiKeySlot.entries) {
                val slotKey = resolveSlotKey(providerId, slot)
                result[slot] = if (slotKey == null) {
                    VaultKeyStatus.MISSING
                } else {
                    inspectSlotStatusLocked(slotKey)
                }
            }
            result
        }
    }

    suspend fun clearProviderKey(
        providerId: String,
        slot: ApiKeySlot
    ): VaultClearResult {
        val slotKey = resolveSlotKey(providerId, slot)
            ?: return VaultClearResult.Failure(
                error = VaultError.INVALID_INPUT,
                userMessage = "Invalid provider identifier."
            )
        return clearApiKey(slotKey = slotKey)
    }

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
                        userMessage = "Invalid or empty API key format."
                    )
                }

                val previousEntry = when (val read = readEntrySafely(slotKey)) {
                    is ReadEntryResult.Success -> read.value
                    is ReadEntryResult.Failure -> {
                        return@withLock VaultSaveResult.Failure(
                            error = read.error,
                            previousKeyPreserved = true,
                            userMessage = read.userMessage
                        )
                    }
                }

                // Correction 1: Never overwrite a CORRUPTED, UNRECOVERABLE, or uncertain slot entry.
                // Corrupted entries remain preserved until the user explicitly confirms Clear in Settings.
                if (!previousEntry.isNullOrEmpty()) {
                    when (inspectSlotStatusLocked(slotKey)) {
                        VaultKeyStatus.PRESENT,
                        VaultKeyStatus.MISSING -> {
                            // Safe to replace valid existing key or empty placeholder.
                        }
                        VaultKeyStatus.CORRUPTED -> {
                            return@withLock VaultSaveResult.Failure(
                                error = VaultError.VAULT_KEY_CORRUPTED,
                                previousKeyPreserved = true,
                                userMessage = "Existing slot entry is corrupted and preserved; clear it in Settings before saving a new key."
                            )
                        }
                        VaultKeyStatus.UNRECOVERABLE -> {
                            return@withLock VaultSaveResult.Failure(
                                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                                previousKeyPreserved = true,
                                userMessage = "Existing slot entry is unrecoverable; clear affected entries in Settings first."
                            )
                        }
                        VaultKeyStatus.TEMPORARY_UNAVAILABLE,
                        VaultKeyStatus.STORAGE_UNCERTAIN -> {
                            return@withLock VaultSaveResult.Failure(
                                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                                previousKeyPreserved = true,
                                userMessage = "Cannot verify existing slot state safely; existing encrypted entry preserved."
                            )
                        }
                    }
                }

                val hasExistingEntries = when (val check = hasAnyStoredEntriesSafely()) {
                    is HasEntriesResult.Success -> check.hasEntries
                    is HasEntriesResult.Failure -> {
                        return@withLock VaultSaveResult.Failure(
                            error = check.error,
                            previousKeyPreserved = true,
                            userMessage = check.userMessage
                        )
                    }
                }

                // Never delete or regenerate the Master Key while any encrypted entry exists.
                val encryptedPayload = when (
                    val enc = encryptPayload(
                        slotKey = slotKey,
                        plaintextKey = normalized,
                        allowMasterKeyReplacement = !hasExistingEntries
                    )
                ) {
                    is EncryptOutcome.Success -> enc.serializedPayload
                    is EncryptOutcome.Failure -> {
                        return@withLock VaultSaveResult.Failure(
                            error = enc.error,
                            previousKeyPreserved = true,
                            userMessage = enc.userMessage
                        )
                    }
                }

                val committed = commitPutSafely(slotKey, encryptedPayload)
                if (committed) {
                    return@withLock VaultSaveResult.Success
                }

                val rolledBack = rollbackEntry(slotKey, previousEntry)
                if (rolledBack) {
                    VaultSaveResult.Failure(
                        error = VaultError.STORAGE_COMMIT_FAILED,
                        previousKeyPreserved = true,
                        userMessage = "Failed to save API key to disk; previous state was preserved."
                    )
                } else {
                    VaultSaveResult.Failure(
                        error = VaultError.STORAGE_STATE_UNCERTAIN,
                        previousKeyPreserved = false,
                        userMessage = "Storage save and rollback both failed; storage state is uncertain."
                    )
                }
            }
        }

    suspend fun retrieveApiKey(slotKey: String): VaultRetrieveResult =
        withContext(Dispatchers.IO) {
            vaultMutex.withLock {
                val stored = when (val read = readEntrySafely(slotKey)) {
                    is ReadEntryResult.Success -> read.value
                    is ReadEntryResult.Failure -> {
                        return@withLock VaultRetrieveResult.Failure(
                            error = read.error,
                            entryCleared = false,
                            userMessage = read.userMessage
                        )
                    }
                }

                if (stored.isNullOrEmpty()) {
                    return@withLock VaultRetrieveResult.Missing
                }

                // Preserve corrupted ciphertext until the user explicitly confirms Clear in Settings.
                val decoded = decodeSerializedPayload(stored)
                    ?: return@withLock VaultRetrieveResult.Failure(
                        error = VaultError.VAULT_KEY_CORRUPTED,
                        entryCleared = false,
                        userMessage = "Stored API key data is corrupted; encrypted entry preserved until you clear it in Settings."
                    )

                decryptPayload(slotKey, decoded.iv, decoded.cipherText)
            }
        }

    suspend fun getKeyStatus(slotKey: String): VaultKeyStatus =
        withContext(Dispatchers.IO) {
            vaultMutex.withLock {
                inspectSlotStatusLocked(slotKey)
            }
        }

    suspend fun clearApiKey(slotKey: String): VaultClearResult =
        withContext(Dispatchers.IO) {
            vaultMutex.withLock {
                val previousEntry = when (val read = readEntrySafely(slotKey)) {
                    is ReadEntryResult.Success -> read.value
                    is ReadEntryResult.Failure -> {
                        return@withLock VaultClearResult.Failure(
                            error = read.error,
                            userMessage = read.userMessage
                        )
                    }
                }

                if (previousEntry == null) {
                    return@withLock VaultClearResult.Success
                }

                val committed = commitRemoveSafely(slotKey)
                if (committed) {
                    return@withLock VaultClearResult.Success
                }

                val rolledBack = rollbackEntry(slotKey, previousEntry)
                if (rolledBack) {
                    VaultClearResult.Failure(
                        error = VaultError.STORAGE_COMMIT_FAILED,
                        userMessage = "Failed to delete API key from disk; previous key remains intact."
                    )
                } else {
                    VaultClearResult.Failure(
                        error = VaultError.STORAGE_STATE_UNCERTAIN,
                        userMessage = "API key deletion and rollback both failed; storage state is uncertain."
                    )
                }
            }
        }

    private fun inspectSlotStatusLocked(slotKey: String): VaultKeyStatus {
        val stored = when (val read = readEntrySafely(slotKey)) {
            is ReadEntryResult.Success -> read.value
            is ReadEntryResult.Failure -> {
                return when (read.error) {
                    VaultError.VAULT_KEY_CORRUPTED -> VaultKeyStatus.CORRUPTED
                    VaultError.VAULT_KEY_UNRECOVERABLE -> VaultKeyStatus.UNRECOVERABLE
                    VaultError.STORAGE_STATE_UNCERTAIN -> VaultKeyStatus.STORAGE_UNCERTAIN
                    else -> VaultKeyStatus.TEMPORARY_UNAVAILABLE
                }
            }
        }

        if (stored.isNullOrEmpty()) {
            return VaultKeyStatus.MISSING
        }

        val decoded = decodeSerializedPayload(stored) ?: return VaultKeyStatus.CORRUPTED

        return verifyMasterKeyAndPayloadUsability(
            slotKey = slotKey,
            iv = decoded.iv,
            cipherText = decoded.cipherText
        )
    }

    private fun verifyMasterKeyAndPayloadUsability(
        slotKey: String,
        iv: ByteArray,
        cipherText: ByteArray
    ): VaultKeyStatus {
        val aadBytes = slotKey.toByteArray(Charsets.UTF_8)
        var plainBytes: ByteArray? = null
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!keyStore.containsAlias(MASTER_KEY_ALIAS)) {
                return VaultKeyStatus.UNRECOVERABLE
            }
            val key = keyStore.getKey(MASTER_KEY_ALIAS, null) as? SecretKey
                ?: return VaultKeyStatus.UNRECOVERABLE

            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
            cipher.init(Cipher.DECRYPT_MODE, key, spec)
            cipher.updateAAD(aadBytes)

            val decryptedBytes = cipher.doFinal(cipherText)
            plainBytes = decryptedBytes
            if (isValidCredentialBytes(decryptedBytes)) {
                VaultKeyStatus.PRESENT
            } else {
                VaultKeyStatus.CORRUPTED
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: KeyPermanentlyInvalidatedException) {
            VaultKeyStatus.UNRECOVERABLE
        } catch (_: UnrecoverableKeyException) {
            VaultKeyStatus.UNRECOVERABLE
        } catch (_: UnrecoverableEntryException) {
            VaultKeyStatus.UNRECOVERABLE
        } catch (_: AEADBadTagException) {
            VaultKeyStatus.CORRUPTED
        } catch (_: BadPaddingException) {
            VaultKeyStatus.CORRUPTED
        } catch (_: IllegalBlockSizeException) {
            VaultKeyStatus.CORRUPTED
        } catch (_: InvalidKeyException) {
            VaultKeyStatus.TEMPORARY_UNAVAILABLE
        } catch (_: IOException) {
            VaultKeyStatus.TEMPORARY_UNAVAILABLE
        } catch (_: SecurityException) {
            VaultKeyStatus.TEMPORARY_UNAVAILABLE
        } catch (_: KeyStoreException) {
            VaultKeyStatus.TEMPORARY_UNAVAILABLE
        } catch (_: ProviderException) {
            VaultKeyStatus.TEMPORARY_UNAVAILABLE
        } catch (_: GeneralSecurityException) {
            VaultKeyStatus.TEMPORARY_UNAVAILABLE
        } catch (_: IllegalStateException) {
            VaultKeyStatus.TEMPORARY_UNAVAILABLE
        } finally {
            plainBytes?.fill(0)
            aadBytes.fill(0)
        }
    }

    private fun encryptPayload(
        slotKey: String,
        plaintextKey: String,
        allowMasterKeyReplacement: Boolean
    ): EncryptOutcome {
        val plaintextBytes = plaintextKey.toByteArray(Charsets.UTF_8)
        if (plaintextBytes.isEmpty() || plaintextBytes.size > MAX_PLAINTEXT_BYTES) {
            plaintextBytes.fill(0)
            return EncryptOutcome.Failure(
                error = VaultError.INVALID_INPUT,
                userMessage = "API key byte length exceeds supported vault limit."
            )
        }

        val aadBytes = slotKey.toByteArray(Charsets.UTF_8)
        return try {
            val secretKey = getOrCreateMasterKey(allowMasterKeyReplacement)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            if (iv == null || iv.size != GCM_IV_LENGTH_BYTES) {
                return EncryptOutcome.Failure(
                    error = VaultError.CRYPTO_OPERATION_FAILED,
                    userMessage = "Failed to generate a secure IV; API key could not be saved."
                )
            }
            cipher.updateAAD(aadBytes)
            val cipherText = cipher.doFinal(plaintextBytes)
            val combined = ByteArray(iv.size + cipherText.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(cipherText, 0, combined, iv.size, cipherText.size)
            val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
            combined.fill(0)
            cipherText.fill(0)
            EncryptOutcome.Success(SERIALIZED_PREFIX + encoded)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: KeyPermanentlyInvalidatedException) {
            if (allowMasterKeyReplacement) {
                safeDeleteMasterKeyAlias()
            }
            EncryptOutcome.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                userMessage = "Existing vault master key is permanently invalidated; clear stored entries and save your key again."
            )
        } catch (_: UnrecoverableKeyException) {
            if (allowMasterKeyReplacement) {
                safeDeleteMasterKeyAlias()
            }
            EncryptOutcome.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                userMessage = "Keystore master key is unrecoverable; clear stored entries and try again."
            )
        } catch (_: UnrecoverableEntryException) {
            if (allowMasterKeyReplacement) {
                safeDeleteMasterKeyAlias()
            }
            EncryptOutcome.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                userMessage = "Keystore entry is unrecoverable; clear stored entries and try again."
            )
        } catch (_: InvalidKeyException) {
            EncryptOutcome.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "Encryption key is temporarily unavailable; existing data is intact, please try again later."
            )
        } catch (_: IOException) {
            EncryptOutcome.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "Android Keystore I/O is temporarily unavailable; existing data is intact, please try again later."
            )
        } catch (_: SecurityException) {
            EncryptOutcome.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "Android Keystore access was temporarily denied; existing data is intact, please try again later."
            )
        } catch (_: KeyStoreException) {
            EncryptOutcome.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "Android Keystore is temporarily unavailable; please try again later."
            )
        } catch (_: ProviderException) {
            EncryptOutcome.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "Security provider is temporarily busy; please try again later."
            )
        } catch (_: GeneralSecurityException) {
            EncryptOutcome.Failure(
                error = VaultError.CRYPTO_OPERATION_FAILED,
                userMessage = "Failed to encrypt API key."
            )
        } catch (_: IllegalStateException) {
            EncryptOutcome.Failure(
                error = VaultError.CRYPTO_OPERATION_FAILED,
                userMessage = "Crypto system state is invalid; API key could not be saved."
            )
        } finally {
            plaintextBytes.fill(0)
            aadBytes.fill(0)
        }
    }

    private fun decryptPayload(
        slotKey: String,
        iv: ByteArray,
        cipherText: ByteArray
    ): VaultRetrieveResult {
        val aadBytes = slotKey.toByteArray(Charsets.UTF_8)
        var plainBytes: ByteArray? = null
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!keyStore.containsAlias(MASTER_KEY_ALIAS)) {
                return VaultRetrieveResult.Failure(
                    error = VaultError.VAULT_KEY_UNRECOVERABLE,
                    entryCleared = false,
                    userMessage = "Vault master key is missing; stored encrypted entries cannot be recovered unless cleared and re-saved."
                )
            }

            val key = keyStore.getKey(MASTER_KEY_ALIAS, null) as? SecretKey
                ?: return VaultRetrieveResult.Failure(
                    error = VaultError.VAULT_KEY_UNRECOVERABLE,
                    entryCleared = false,
                    userMessage = "Vault master key reference could not be obtained; stored entry preserved."
                )

            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
            cipher.init(Cipher.DECRYPT_MODE, key, spec)
            cipher.updateAAD(aadBytes)
            val decryptedBytes = cipher.doFinal(cipherText)
            plainBytes = decryptedBytes
            val decrypted = String(decryptedBytes, Charsets.UTF_8)

            if (!isValidCredentialFormat(decrypted)) {
                return VaultRetrieveResult.Failure(
                    error = VaultError.VAULT_KEY_CORRUPTED,
                    entryCleared = false,
                    userMessage = "Stored API key format is invalid; encrypted entry preserved until cleared in Settings."
                )
            }
            VaultRetrieveResult.Success(decrypted)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: AEADBadTagException) {
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_KEY_CORRUPTED,
                entryCleared = false,
                userMessage = "Stored API key data is corrupted (AEAD mismatch); entry preserved until cleared in Settings."
            )
        } catch (_: KeyPermanentlyInvalidatedException) {
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                entryCleared = false,
                userMessage = "Vault master key permanently invalidated due to device security changes; stored entries preserved."
            )
        } catch (_: UnrecoverableKeyException) {
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                entryCleared = false,
                userMessage = "Vault master key is unrecoverable; stored entries preserved."
            )
        } catch (_: UnrecoverableEntryException) {
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_KEY_UNRECOVERABLE,
                entryCleared = false,
                userMessage = "Vault master key entry is unrecoverable; stored entries preserved."
            )
        } catch (_: InvalidKeyException) {
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                entryCleared = false,
                userMessage = "Keystore key is temporarily unavailable; stored key remains intact."
            )
        } catch (_: IOException) {
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                entryCleared = false,
                userMessage = "Android Keystore I/O is temporarily unavailable; stored key remains intact."
            )
        } catch (_: SecurityException) {
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                entryCleared = false,
                userMessage = "Android Keystore access is temporarily restricted; stored key remains intact."
            )
        } catch (_: BadPaddingException) {
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_KEY_CORRUPTED,
                entryCleared = false,
                userMessage = "Stored API key ciphertext is corrupted; entry preserved until cleared in Settings."
            )
        } catch (_: IllegalBlockSizeException) {
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_KEY_CORRUPTED,
                entryCleared = false,
                userMessage = "Stored API key block data is corrupted; entry preserved until cleared in Settings."
            )
        } catch (_: KeyStoreException) {
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                entryCleared = false,
                userMessage = "Android Keystore is temporarily unavailable; stored key remains intact."
            )
        } catch (_: ProviderException) {
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                entryCleared = false,
                userMessage = "Security provider is temporarily busy; stored key remains intact."
            )
        } catch (_: GeneralSecurityException) {
            VaultRetrieveResult.Failure(
                error = VaultError.CRYPTO_OPERATION_FAILED,
                entryCleared = false,
                userMessage = "Security error while decrypting API key; stored data remains intact."
            )
        } catch (_: IllegalStateException) {
            VaultRetrieveResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                entryCleared = false,
                userMessage = "Crypto state is temporarily unavailable; stored key remains intact."
            )
        } finally {
            plainBytes?.fill(0)
            aadBytes.fill(0)
        }
    }

    private fun getOrCreateMasterKey(allowMasterKeyReplacement: Boolean): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(MASTER_KEY_ALIAS)) {
            try {
                val existing = keyStore.getKey(MASTER_KEY_ALIAS, null) as? SecretKey
                if (existing != null) {
                    return existing
                }
                if (!allowMasterKeyReplacement) {
                    throw UnrecoverableKeyException("Existing master key reference is unavailable.")
                }
            } catch (e: KeyPermanentlyInvalidatedException) {
                if (!allowMasterKeyReplacement) throw e
                safeDeleteMasterKeyAlias()
            } catch (e: UnrecoverableKeyException) {
                if (!allowMasterKeyReplacement) throw e
                safeDeleteMasterKeyAlias()
            } catch (e: UnrecoverableEntryException) {
                if (!allowMasterKeyReplacement) throw e
                safeDeleteMasterKeyAlias()
            }
        } else if (!allowMasterKeyReplacement) {
            throw UnrecoverableKeyException("Master key missing while encrypted entries exist.")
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

    private fun readEntrySafely(slotKey: String): ReadEntryResult {
        return try {
            ReadEntryResult.Success(prefs.getString(slotKey, null))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: ClassCastException) {
            ReadEntryResult.Failure(
                error = VaultError.VAULT_KEY_CORRUPTED,
                userMessage = "Stored entry type is invalid; existing data remains intact."
            )
        } catch (_: SecurityException) {
            ReadEntryResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "Storage read permission temporarily failed."
            )
        } catch (_: IllegalStateException) {
            ReadEntryResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "Storage is temporarily not ready; please try again later."
            )
        } catch (_: RuntimeException) {
            ReadEntryResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "Temporary error reading storage; existing data remains intact."
            )
        }
    }

    private fun hasAnyStoredEntriesSafely(): HasEntriesResult {
        return try {
            val allEntries = prefs.all
            val hasEntries = allEntries.values.any { value ->
                value is String && value.isNotEmpty()
            }
            HasEntriesResult.Success(hasEntries)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SecurityException) {
            HasEntriesResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "Unable to verify vault storage."
            )
        } catch (_: IllegalStateException) {
            HasEntriesResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "Vault storage is temporarily not ready."
            )
        } catch (_: RuntimeException) {
            HasEntriesResult.Failure(
                error = VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                userMessage = "Temporary error verifying vault storage."
            )
        }
    }

    private fun commitPutSafely(slotKey: String, serializedPayload: String): Boolean {
        return try {
            prefs.edit().putString(slotKey, serializedPayload).commit()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalStateException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun commitRemoveSafely(slotKey: String): Boolean {
        return try {
            prefs.edit().remove(slotKey).commit()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalStateException) {
            false
        } catch (_: RuntimeException) {
            false
        }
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
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalStateException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun safeDeleteMasterKeyAlias() {
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(MASTER_KEY_ALIAS)) {
                keyStore.deleteEntry(MASTER_KEY_ALIAS)
            }
        } catch (_: IOException) {
            // Best-effort cleanup when vault has no remaining encrypted entries.
        } catch (_: SecurityException) {
            // Best-effort cleanup.
        } catch (_: KeyStoreException) {
            // Best-effort cleanup.
        } catch (_: GeneralSecurityException) {
            // Best-effort cleanup.
        } catch (_: RuntimeException) {
            // Best-effort cleanup.
        }
    }

    private fun decodeSerializedPayload(serialized: String): DecodedPayload? {
        if (!serialized.startsWith(SERIALIZED_PREFIX)) return null
        val base64Part = serialized.removePrefix(SERIALIZED_PREFIX)
        if (base64Part.isEmpty() || base64Part.length > MAX_BASE64_PAYLOAD_LENGTH) {
            return null
        }

        val rawBytes = try {
            Base64.decode(base64Part, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return null
        }

        if (rawBytes.size < MIN_RAW_PAYLOAD_BYTES || rawBytes.size > MAX_RAW_PAYLOAD_BYTES) {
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

    private fun isValidCredentialBytes(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_PLAINTEXT_BYTES) return false
        for (b in bytes) {
            val unsigned = b.toInt() and 0xFF
            if (unsigned <= 0x20 || unsigned == 0x7F) {
                return false
            }
        }
        return true
    }

    private data class DecodedPayload(
        val iv: ByteArray,
        val cipherText: ByteArray
    )

    private sealed interface ReadEntryResult {
        data class Success(val value: String?) : ReadEntryResult
        data class Failure(val error: VaultError, val userMessage: String) : ReadEntryResult
    }

    private sealed interface HasEntriesResult {
        data class Success(val hasEntries: Boolean) : HasEntriesResult
        data class Failure(val error: VaultError, val userMessage: String) : HasEntriesResult
    }

    private sealed interface EncryptOutcome {
        data class Success(val serializedPayload: String) : EncryptOutcome
        data class Failure(val error: VaultError, val userMessage: String) : EncryptOutcome
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val MASTER_KEY_ALIAS = "morvax_api_key_master_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val AES_KEY_SIZE_BITS = 256
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val GCM_TAG_LENGTH_BYTES = 16

        private const val VAULT_PREFS_NAME = "morvax_secure_vault"
        private const val SERIALIZED_PREFIX = "v1:"
        private const val MAX_KEY_LENGTH = 512
        private const val MAX_PLAINTEXT_BYTES = 2048
        private const val MIN_RAW_PAYLOAD_BYTES = GCM_IV_LENGTH_BYTES + 1 + GCM_TAG_LENGTH_BYTES
        private const val MAX_RAW_PAYLOAD_BYTES =
            GCM_IV_LENGTH_BYTES + MAX_PLAINTEXT_BYTES + GCM_TAG_LENGTH_BYTES
        private const val MAX_BASE64_PAYLOAD_LENGTH =
            ((MAX_RAW_PAYLOAD_BYTES + 2) / 3) * 4

        private val PROVIDER_ID_REGEX = Regex("^[A-Z0-9_]{2,32}$")
        const val SLOT_GEMINI = "provider_key_gemini"

        fun resolveSlotKey(providerId: String, slot: ApiKeySlot): String? {
            val normalized = providerId.trim().uppercase(Locale.US)
            if (!PROVIDER_ID_REGEX.matches(normalized)) return null
            if (normalized == "GEMINI" && slot == ApiKeySlot.PRIMARY) {
                return SLOT_GEMINI
            }
            return "provider_key_${normalized.lowercase(Locale.US)}_${slot.keySuffix}"
        }
    }
}
