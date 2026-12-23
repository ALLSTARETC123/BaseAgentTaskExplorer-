package com.example.data

import android.content.Context
import android.util.Log
import androidx.annotation.Keep
import com.example.R
import com.example.core.VaultSecret
import com.example.crypto.EncryptedSecretBlob
import com.example.crypto.PassphraseCrypto
import com.google.firebase.Timestamp
import com.google.firebase.auth.auth
import com.google.firebase.Firebase
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.IgnoreExtraProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

enum class OperationType {
    CREATE,
    UPDATE,
    DELETE,
    LIST,
    GET
}

@Keep
@IgnoreExtraProperties
data class UserConfigDoc(
    val userId: String = "",
    val smartAccountAddress: String = "",
    val sweepDestination: String = "",
    val expectedOwnerAddress: String = "",
    val systemWalletAddress: String = "",
    val fundingMode: String = "direct_eoa_signer",
    val baseRpcUrl: String = "",
    val agentName: String = "BaseAgent Node",
    val agentDescription: String = "",
    val agentProvider: String = "BaseAgent Operator",
    val agentCardUrl: String = "",
    val erc8004AgentId: String = "",
    val mode: String = "active_scan",
    val shadowMode: Boolean = false,
    val killSwitch: Boolean = false,
    val sweepThresholdUsd: Double = 15.0,
    val gasCreditUsd: Double = 0.0,
    val scannerIntervalSec: Long = 120L,
    val hasVaultBackup: Boolean = false,
    val createdAt: Timestamp? = null,
    val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class EncryptedVaultDoc(
    val userId: String = "",
    val secretName: String = "",
    val ciphertextB64: String = "",
    val saltB64: String = "",
    val ivB64: String = "",
    val iterations: Long = PassphraseCrypto.DEFAULT_ITERATIONS.toLong(),
    val createdAt: Timestamp? = null,
    val updatedAt: Timestamp? = null
)

data class VaultRestoreResult(
    val secrets: Map<VaultSecret, String>,
    val skippedNames: List<String> = emptyList(),
    val totalStored: Int = 0
)

class CloudSyncRepository(context: Context) {
    private val appContext = context.applicationContext
    private val dbScope: String = appContext.getString(R.string.firestore_database_id)
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance(dbScope)

    companion object {
        private const val TAG = "CloudSyncRepository"
        private const val CONFIG_DOC_ID = "main"

        /** Keeps API-keyed RPC URLs out of plaintext config docs; full URLs sync via encrypted vault instead. */
        fun sanitizePublicRpcUrl(rpcUrl: String): String {
            val trimmed = rpcUrl.trim()
            if (trimmed.isEmpty()) return ""
            val lower = trimmed.lowercase()
            val containsApiToken = lower.contains("/v2/") ||
                lower.contains("/v3/") ||
                lower.contains("apikey") ||
                lower.contains("api_key") ||
                lower.contains("token=") ||
                lower.contains("alchemy.com") ||
                lower.contains("infura.io") ||
                lower.contains("quiknode") ||
                lower.contains("drpc.org") ||
                lower.contains("blastapi") ||
                lower.contains("ankr.com/base/")
            return if (containsApiToken) "" else trimmed.take(512)
        }
    }

    private fun requireUserId(uidOverride: String? = null): String {
        val uid = uidOverride?.takeIf { it.isNotBlank() } ?: Firebase.auth.currentUser?.uid
        if (uid.isNullOrBlank()) {
            throw SecurityException("Google Sign-In required to access cloud storage")
        }
        return uid
    }

    private fun googleAccountVaultKey(uid: String): String =
        PassphraseCrypto.deriveGoogleAccountVaultSecret(uid, dbScope)

    private fun configRef(uid: String) =
        db.collection("users").document(uid).collection("config").document(CONFIG_DOC_ID)

    private fun vaultCol(uid: String) =
        db.collection("users").document(uid).collection("vault")

    private fun handleFirestoreError(error: Exception, op: OperationType, path: String) {
        if (error is CancellationException) throw error
        val code = (error as? FirebaseFirestoreException)?.code?.name ?: error.javaClass.simpleName
        Log.e(TAG, "Firestore $op failed at $path [$code]: ${error.message}")
    }

    suspend fun loadConfig(uidOverride: String? = null): Result<UserConfigDoc?> {
        val uid = runCatching { requireUserId(uidOverride) }.getOrElse { return Result.failure(it) }
        val path = "users/$uid/config/$CONFIG_DOC_ID"
        return try {
            val snap = configRef(uid).get().await()
            if (!snap.exists()) return Result.success(null)
            val parsed = snap.toObject(UserConfigDoc::class.java)
            val estCreated = snap.getTimestamp("createdAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            val estUpdated = snap.getTimestamp("updatedAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            Result.success(parsed?.copy(createdAt = estCreated, updatedAt = estUpdated))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, path)
            Result.failure(e)
        }
    }

    suspend fun saveConfig(
        settings: SettingsEntity,
        baseRpcUrl: String,
        hasVaultBackup: Boolean,
        uidOverride: String? = null
    ): Result<Unit> {
        val uid = runCatching { requireUserId(uidOverride) }.getOrElse { return Result.failure(it) }
        val path = "users/$uid/config/$CONFIG_DOC_ID"
        return try {
            val ref = configRef(uid)
            val existing = ref.get().await()
            val safeMode = settings.mode.takeIf { it in setOf("idle", "passive", "active_scan", "working") } ?: "active_scan"
            val safeFunding = settings.fundingMode.takeIf {
                it in setOf("direct_eoa_signer", "paymaster_sponsored", "system_wallet_self_funded")
            } ?: "direct_eoa_signer"
            val payload = hashMapOf<String, Any?>(
                "smartAccountAddress" to settings.smartAccountAddress.take(64),
                "sweepDestination" to settings.sweepDestination.take(64),
                "expectedOwnerAddress" to settings.expectedOwnerAddress.take(64),
                "systemWalletAddress" to settings.systemWalletAddress.take(64),
                "fundingMode" to safeFunding,
                "baseRpcUrl" to sanitizePublicRpcUrl(baseRpcUrl),
                "agentName" to settings.agentName.ifBlank { "BaseAgent Node" }.take(120),
                "agentDescription" to settings.agentDescription.take(1000),
                "agentProvider" to settings.agentProvider.take(160),
                "agentCardUrl" to settings.agentCardUrl.take(512),
                "erc8004AgentId" to settings.erc8004AgentId.take(128),
                "mode" to safeMode,
                "shadowMode" to settings.shadowMode,
                "killSwitch" to settings.killSwitch,
                "sweepThresholdUsd" to settings.sweepThresholdUsd,
                "gasCreditUsd" to settings.gasCreditUsd,
                "scannerIntervalSec" to settings.scannerIntervalSec.coerceIn(10, 86400).toLong(),
                "hasVaultBackup" to hasVaultBackup,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (existing.exists()) {
                ref.update(payload.filterValues { it != null }).await()
            } else {
                payload["userId"] = uid
                payload["createdAt"] = FieldValue.serverTimestamp()
                ref.set(payload.filterValues { it != null }).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun countEncryptedSecrets(uidOverride: String? = null): Result<Int> {
        val uid = runCatching { requireUserId(uidOverride) }.getOrElse { return Result.failure(it) }
        val path = "users/$uid/vault"
        return try {
            val snap = vaultCol(uid).get().await()
            Result.success(snap.size())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, path)
            Result.failure(e)
        }
    }

    suspend fun upsertEncryptedSecretWithGoogleAccount(
        secret: VaultSecret,
        plaintext: String,
        uidOverride: String? = null
    ): Result<Unit> {
        val uid = runCatching { requireUserId(uidOverride) }.getOrElse { return Result.failure(it) }
        if (plaintext.isBlank()) {
            return deleteVaultSecret(secret, uid)
        }
        return backupSecretsEncrypted(
            secrets = mapOf(secret to plaintext),
            passphrase = googleAccountVaultKey(uid),
            uidOverride = uid
        ).map { Unit }
    }

    suspend fun deleteVaultSecret(
        secret: VaultSecret,
        uidOverride: String? = null
    ): Result<Unit> {
        val uid = runCatching { requireUserId(uidOverride) }.getOrElse { return Result.failure(it) }
        val path = "users/$uid/vault/${secret.envName}"
        return try {
            vaultCol(uid).document(secret.envName).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    suspend fun syncVaultWithGoogleAccount(
        secrets: Map<VaultSecret, String>,
        uidOverride: String? = null
    ): Result<Int> {
        val uid = runCatching { requireUserId(uidOverride) }.getOrElse { return Result.failure(it) }
        return backupSecretsEncrypted(
            secrets = secrets,
            passphrase = googleAccountVaultKey(uid),
            uidOverride = uid
        )
    }

    suspend fun backupSecretsEncrypted(
        secrets: Map<VaultSecret, String>,
        passphrase: String,
        uidOverride: String? = null
    ): Result<Int> {
        val uid = runCatching { requireUserId(uidOverride) }.getOrElse { return Result.failure(it) }
        if (passphrase.length < 6) {
            return Result.failure(IllegalArgumentException("Passphrase must be at least 6 characters"))
        }
        val path = "users/$uid/vault"
        return try {
            var count = 0
            val col = vaultCol(uid)
            for ((secret, plaintext) in secrets) {
                if (plaintext.isBlank()) continue
                val blob = withContext(Dispatchers.Default) {
                    PassphraseCrypto.encrypt(plaintext, passphrase)
                }
                val docRef = col.document(secret.envName)
                val existing = docRef.get().await()
                val payload = hashMapOf<String, Any?>(
                    "ciphertextB64" to blob.ciphertextB64,
                    "saltB64" to blob.saltB64,
                    "ivB64" to blob.ivB64,
                    "iterations" to blob.iterations,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                if (existing.exists()) {
                    docRef.update(payload.filterValues { it != null }).await()
                } else {
                    payload["userId"] = uid
                    payload["secretName"] = secret.envName
                    payload["createdAt"] = FieldValue.serverTimestamp()
                    docRef.set(payload.filterValues { it != null }).await()
                }
                count++
            }
            Result.success(count)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun restoreSecretsWithGoogleAccount(
        uidOverride: String? = null
    ): Result<VaultRestoreResult> {
        val uid = runCatching { requireUserId(uidOverride) }.getOrElse { return Result.failure(it) }
        return restoreSecretsInternal(
            passphrase = googleAccountVaultKey(uid),
            uid = uid,
            allowAllSkippedForAutoSync = true
        )
    }

    suspend fun restoreSecretsEncrypted(
        passphrase: String,
        uidOverride: String? = null
    ): Result<Map<VaultSecret, String>> = restoreSecretsDetailed(passphrase, uidOverride).map { it.secrets }

    suspend fun restoreSecretsDetailed(
        passphrase: String,
        uidOverride: String? = null
    ): Result<VaultRestoreResult> {
        val uid = runCatching { requireUserId(uidOverride) }.getOrElse { return Result.failure(it) }
        if (passphrase.trim().length < 6) {
            return Result.failure(IllegalArgumentException("Enter your backup passphrase (6+ chars)"))
        }
        return restoreSecretsInternal(
            passphrase = passphrase,
            uid = uid,
            allowAllSkippedForAutoSync = false
        )
    }

    private suspend fun restoreSecretsInternal(
        passphrase: String,
        uid: String,
        allowAllSkippedForAutoSync: Boolean
    ): Result<VaultRestoreResult> {
        val path = "users/$uid/vault"
        val snap = try {
            vaultCol(uid).get().await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, path)
            return Result.failure(e)
        }
        if (snap.isEmpty) {
            return Result.success(VaultRestoreResult(secrets = emptyMap(), totalStored = 0))
        }

        val out = mutableMapOf<VaultSecret, String>()
        val failedNames = mutableListOf<String>()
        var totalRecognized = 0
        for (doc in snap.documents) {
            val entry = doc.toObject(EncryptedVaultDoc::class.java) ?: continue
            val secretEnum = VaultSecret.entries.firstOrNull {
                it.envName == doc.id || it.envName == entry.secretName
            } ?: continue
            totalRecognized++
            try {
                val plaintext = withContext(Dispatchers.Default) {
                    PassphraseCrypto.decryptFlexible(
                        EncryptedSecretBlob(
                            ciphertextB64 = entry.ciphertextB64,
                            saltB64 = entry.saltB64,
                            ivB64 = entry.ivB64,
                            iterations = entry.iterations
                        ),
                        passphrase
                    )
                }
                out[secretEnum] = plaintext
            } catch (_: javax.crypto.AEADBadTagException) {
                failedNames += secretEnum.envName
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Skipping malformed vault entry ${secretEnum.envName}: ${e.message}")
                failedNames += secretEnum.envName
            } catch (e: Exception) {
                Log.w(TAG, "Skipping unreadable vault entry ${secretEnum.envName} [${e.javaClass.simpleName}]")
                failedNames += secretEnum.envName
            }
        }

        if (!allowAllSkippedForAutoSync && out.isEmpty() && failedNames.isNotEmpty()) {
            Log.w(TAG, "Vault decrypt mismatch for ${failedNames.size}/$totalRecognized saved secret(s) at $path")
            return Result.failure(
                IllegalArgumentException(
                    "Incorrect passphrase — couldn't decrypt $totalRecognized saved secret(s). Check spelling (use the eye icon) or tap Backup Keys with a new passphrase to overwrite."
                )
            )
        }
        if (failedNames.isNotEmpty()) {
            Log.w(TAG, "Partially restored ${out.size}/$totalRecognized vault secret(s); ${failedNames.size} skipped")
        }
        return Result.success(
            VaultRestoreResult(
                secrets = out,
                skippedNames = failedNames,
                totalStored = totalRecognized
            )
        )
    }
}
