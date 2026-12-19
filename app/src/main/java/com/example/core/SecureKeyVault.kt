package com.example.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class VaultSecret(val envName: String, val label: String, val requiredForOnchain: Boolean, val requiredForEarning: Boolean) {
    BASEDAGENTS_ED25519_KEY("BASEDAGENTS_ED25519_KEY", "BasedAgents Ed25519 Identity Key", false, true),
    SMART_ACCOUNT_ADDRESS("SMART_ACCOUNT_ADDRESS", "Existing Smart Account Sender", true, true),
    EXPECTED_OWNER_ADDRESS("EXPECTED_OWNER_ADDRESS", "Expected Owner Signer (Optional)", false, false),
    AGENT_OWNER_PRIVATE_KEY("AGENT_OWNER_PRIVATE_KEY", "System Signer Private Key", true, false),
    CDP_PAYMASTER_URL("CDP_PAYMASTER_URL", "CDP Paymaster & Bundler URL", true, false),
    CDP_PAYMASTER_POLICY_ID("CDP_PAYMASTER_POLICY_ID", "CDP Policy ID (Logging)", false, false),
    CDP_CLIENT_API_KEY("CDP_CLIENT_API_KEY", "CDP Client API Key (Optional)", false, false),
    BOUNTYBOOK_API_KEY("BOUNTYBOOK_API_KEY", "BountyBook API Token (Optional)", false, false),
    CLAWLANCER_API_KEY("CLAWLANCER_API_KEY", "Clawlancer API Token (Optional)", false, false),
    BASE_RPC_URL("BASE_RPC_URL", "Custom Base Mainnet RPC (Optional)", false, false),
    SYSTEM_WALLET_PRIVATE_KEY("SYSTEM_WALLET_PRIVATE_KEY", "System Gas Wallet Key (Generated / Optional)", false, false)
}

/**
 * Hardware/Android Keystore AES-256-GCM encrypted local vault.
 * Never logs, prints, or returns raw secret values to UI layers — UI only queries status().
 */
class SecureKeyVault(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val TAG = "SecureKeyVault"
        private const val PREFS_NAME = "baseagent_keystore_vault_v1"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "baseagent_aes_master_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val IV_LENGTH = 12
    }

    private fun getOrCreateMasterKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    fun putSecret(secret: VaultSecret, rawValue: String): Boolean {
        val trimmed = rawValue.trim()
        if (trimmed.isEmpty()) {
            return removeSecret(secret)
        }
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
            val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
            prefs.edit().putString(secret.envName, encoded).commit()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to encrypt secret ${secret.envName}", e)
            false
        }
    }

    internal fun getSecret(secret: VaultSecret): String? {
        val encoded = prefs.getString(secret.envName, null) ?: return null
        return try {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= IV_LENGTH) return null
            val iv = combined.copyOfRange(0, IV_LENGTH)
            val ciphertext = combined.copyOfRange(IV_LENGTH, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decrypt secret ${secret.envName}", e)
            null
        }
    }

    fun removeSecret(secret: VaultSecret): Boolean {
        return prefs.edit().remove(secret.envName).commit()
    }

    fun isSet(secret: VaultSecret): Boolean {
        return !prefs.getString(secret.envName, null).isNullOrBlank()
    }

    fun allStatuses(): Map<VaultSecret, Boolean> {
        return VaultSecret.entries.associateWith { isSet(it) }
    }

    internal fun allSetSecrets(): Map<VaultSecret, String> {
        return VaultSecret.entries.mapNotNull { secret ->
            getSecret(secret)?.takeIf { it.isNotBlank() }?.let { secret to it }
        }.toMap()
    }

    fun getSmartAccountAddress(): String {
        return getSecret(VaultSecret.SMART_ACCOUNT_ADDRESS)?.takeIf { ChainConstants.isValidEthAddress(it) }.orEmpty()
    }

    fun getBaseRpcUrl(): String {
        val custom = getSecret(VaultSecret.BASE_RPC_URL)?.trim()
        return if (!custom.isNullOrEmpty() && (custom.startsWith("https://") || custom.startsWith("http://"))) {
            custom
        } else {
            ChainConstants.DEFAULT_BASE_RPC_URL
        }
    }
}
