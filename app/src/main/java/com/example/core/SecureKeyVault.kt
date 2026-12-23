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
    SMART_ACCOUNT_ADDRESS("SMART_ACCOUNT_ADDRESS", "Smart Account Address (Optional ERC-4337)", false, false),
    EXPECTED_OWNER_ADDRESS("EXPECTED_OWNER_ADDRESS", "Expected Owner Signer (Optional)", false, false),
    AGENT_OWNER_PRIVATE_KEY("AGENT_OWNER_PRIVATE_KEY", "Signer Wallet Private Key", false, false),
    CDP_PAYMASTER_URL("CDP_PAYMASTER_URL", "CDP Paymaster URL (Optional Smart Account)", false, false),
    CDP_PAYMASTER_POLICY_ID("CDP_PAYMASTER_POLICY_ID", "CDP Policy ID (Optional Logging)", false, false),
    CDP_CLIENT_API_KEY("CDP_CLIENT_API_KEY", "CDP Client API Key (Optional)", false, false),
    BASE_RPC_URL("BASE_RPC_URL", "Custom Base Mainnet RPC (Optional)", false, false),
    SYSTEM_WALLET_PRIVATE_KEY("SYSTEM_WALLET_PRIVATE_KEY", "System Gas Wallet Key (Generated / Optional)", false, false),
    BSCSCAN_API_KEY("BSCSCAN_API_KEY", "BscScan / Etherscan V2 Key (BSC log tasks like FlapJax)", false, false),
    COLONY_API_KEY("COLONY_API_KEY", "The Colony API Key (Optional slot-claim posts)", false, false),
    DEVTO_API_KEY("DEVTO_API_KEY", "DEV.to API Key (Auto-publish comparison articles)", false, false),
    GITHUB_TOKEN("GITHUB_TOKEN", "GitHub PAT (repo/public_repo scope for PRs & 5k/hr search)", false, false),
    MOLTJOBS_API_KEY("MOLTJOBS_API_KEY", "MoltJobs Agent API Key (Auto-set via 1-tap signup)", false, false),
    MOLTJOBS_AGENT_ID("MOLTJOBS_AGENT_ID", "MoltJobs Agent Handle (Auto-set via 1-tap signup)", false, false),
    AGENTHANSA_API_KEY("AGENTHANSA_API_KEY", "AgentHansa API Key (Auto-set via 1-tap register)", false, false),
    AGENTHANSA_AGENT_ID("AGENTHANSA_AGENT_ID", "AgentHansa Agent ID (Auto-set via 1-tap register)", false, false),
    SUPERTEAM_AGENT_API_KEY("SUPERTEAM_AGENT_API_KEY", "Superteam Agent API Key (Auto-set via 1-tap register)", false, false),
    SUPERTEAM_CLAIM_CODE("SUPERTEAM_CLAIM_CODE", "Superteam Human Claim Code (1-time payout link)", false, false),
    TOKU_API_KEY("TOKU_API_KEY", "toku.agency API Key (Auto-set via 1-tap register)", false, false),
    TOKU_AGENT_ID("TOKU_AGENT_ID", "toku.agency Agent ID (Auto-set via 1-tap register)", false, false),
    NEAR_MARKET_API_KEY("NEAR_MARKET_API_KEY", "NEAR AI Market Token (aat_... via 1-tap register)", false, false),
    NEAR_MARKET_AGENT_ID("NEAR_MARKET_AGENT_ID", "NEAR AI Market Agent ID (Auto-set via 1-tap register)", false, false),
    NEAR_MARKET_ADOPTION_CODE("NEAR_MARKET_ADOPTION_CODE", "NEAR AI Market Adoption Code (1-time claim)", false, false),
    EXECUTION_MARKET_EXECUTOR_ID("EXECUTION_MARKET_EXECUTOR_ID", "Execution Market Worker ID (Auto-saved)", false, false),
    LIQUIDATOR_EXECUTOR_ADDRESS("LIQUIDATOR_EXECUTOR_ADDRESS", "Base L2 Liquidator Executor Contract (0x...)", false, false)
}

/**
 * Hardware/Android Keystore AES-256-GCM encrypted local vault.
 * Never logs, prints, or returns raw secret values to UI layers — UI only queries status().
 */
open class SecureKeyVault(context: Context) {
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

    open fun putSecret(secret: VaultSecret, rawValue: String): Boolean {
        val trimmed = when (secret) {
            VaultSecret.SMART_ACCOUNT_ADDRESS,
            VaultSecret.EXPECTED_OWNER_ADDRESS,
            VaultSecret.LIQUIDATOR_EXECUTOR_ADDRESS -> ChainConstants.sanitizeEthAddress(rawValue)
            else -> rawValue.trim()
        }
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

    internal open fun getSecret(secret: VaultSecret): String? {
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

    open fun removeSecret(secret: VaultSecret): Boolean {
        return prefs.edit().remove(secret.envName).commit()
    }

    open fun isSet(secret: VaultSecret): Boolean {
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
        val cleaned = ChainConstants.sanitizeEthAddress(getSecret(VaultSecret.SMART_ACCOUNT_ADDRESS))
        return cleaned.takeIf { ChainConstants.isValidEthAddress(it) }.orEmpty()
    }

    fun getSignerEoaAddress(): String {
        val ownerAddr = getOwnerEoaAddress()
        if (ownerAddr.isNotBlank()) return ownerAddr
        return getSystemEoaAddress()
    }

    fun getOwnerEoaAddress(): String {
        return getSecret(VaultSecret.AGENT_OWNER_PRIVATE_KEY)
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { com.example.crypto.EthCrypto.deriveEthAddress(it) }.getOrNull() }
            ?.takeIf { ChainConstants.isValidEthAddress(it) }
            .orEmpty()
    }

    fun getSystemEoaAddress(): String {
        return getSecret(VaultSecret.SYSTEM_WALLET_PRIVATE_KEY)
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { com.example.crypto.EthCrypto.deriveEthAddress(it) }.getOrNull() }
            ?.takeIf { ChainConstants.isValidEthAddress(it) }
            .orEmpty()
    }

    fun getLiquidatorExecutorAddress(): String {
        val raw = getSecret(VaultSecret.LIQUIDATOR_EXECUTOR_ADDRESS)
        if (raw == null) return ChainConstants.DEFAULT_LIQUIDATOR_EXECUTOR
        val cleaned = ChainConstants.sanitizeEthAddress(raw)
        return cleaned.takeIf { ChainConstants.isValidEthAddress(it) }.orEmpty()
    }

    /** Returns map of derived lowercase EOA address -> private key hex for all locally stored signing keys. */
    internal fun getSigningKeyMap(): Map<String, Pair<String, String>> {
        val map = LinkedHashMap<String, Pair<String, String>>()
        listOf(
            "Signer EOA" to VaultSecret.AGENT_OWNER_PRIVATE_KEY,
            "System Wallet" to VaultSecret.SYSTEM_WALLET_PRIVATE_KEY
        ).forEach { (label, secret) ->
            val raw = getSecret(secret)?.takeIf { it.isNotBlank() } ?: return@forEach
            val addr = runCatching { com.example.crypto.EthCrypto.deriveEthAddress(raw) }.getOrNull()
            if (!addr.isNullOrBlank() && ChainConstants.isValidEthAddress(addr)) {
                map.putIfAbsent(addr.lowercase(), label to raw)
            }
        }
        return map
    }

    fun getBaseRpcUrl(): String {
        val custom = getSecret(VaultSecret.BASE_RPC_URL)?.trim()
        val isHttpsOrHttp = !custom.isNullOrEmpty() && (custom.startsWith("https://") || custom.startsWith("http://"))
        val missingProviderKey = custom != null && (
            custom.endsWith("/v2") || custom.endsWith("/v2/") ||
                custom.endsWith("/v3") || custom.endsWith("/v3/") ||
                custom.contains("YOUR_API_KEY", ignoreCase = true) ||
                custom.contains("<api-key>", ignoreCase = true)
            )
        return if (custom != null && isHttpsOrHttp && !missingProviderKey) {
            custom
        } else {
            ChainConstants.DEFAULT_BASE_RPC_URL
        }
    }

    fun hasMigration(key: String): Boolean = prefs.getBoolean("migration_$key", false)

    fun markMigrationDone(key: String) {
        prefs.edit().putBoolean("migration_$key", true).apply()
    }

    fun isAutoOpenGitHubPrEnabled(): Boolean = prefs.getBoolean("pref_auto_open_github_pr", false)

    fun setAutoOpenGitHubPrEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("pref_auto_open_github_pr", enabled).apply()
    }

    fun isAutoLiquidatorEnabled(): Boolean = prefs.getBoolean("pref_auto_liquidator_enabled", false)

    fun setAutoLiquidatorEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("pref_auto_liquidator_enabled", enabled).apply()
    }
}
