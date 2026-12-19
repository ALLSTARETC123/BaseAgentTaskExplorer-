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
import kotlinx.coroutines.tasks.await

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
    val fundingMode: String = "paymaster_sponsored",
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

class CloudSyncRepository(context: Context) {
    private val appContext = context.applicationContext
    private val db: FirebaseFirestore =
        FirebaseFirestore.getInstance(appContext.getString(R.string.firestore_database_id))

    companion object {
        private const val TAG = "CloudSyncRepository"
        private const val CONFIG_DOC_ID = "main"
    }

    private fun requireUserId(uidOverride: String? = null): String {
        val uid = uidOverride?.takeIf { it.isNotBlank() } ?: Firebase.auth.currentUser?.uid
        if (uid.isNullOrBlank()) {
            throw SecurityException("Google Sign-In required to access cloud storage")
        }
        return uid
    }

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
                it in setOf("paymaster_sponsored", "system_wallet_self_funded")
            } ?: "paymaster_sponsored"
            val payload = hashMapOf<String, Any?>(
                "smartAccountAddress" to settings.smartAccountAddress.take(64),
                "sweepDestination" to settings.sweepDestination.take(64),
                "expectedOwnerAddress" to settings.expectedOwnerAddress.take(64),
                "systemWalletAddress" to settings.systemWalletAddress.take(64),
                "fundingMode" to safeFunding,
                "baseRpcUrl" to baseRpcUrl.take(512),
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
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, path)
            Result.failure(e)
        }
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
                val blob = PassphraseCrypto.encrypt(plaintext, passphrase)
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
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun restoreSecretsEncrypted(
        passphrase: String,
        uidOverride: String? = null
    ): Result<Map<VaultSecret, String>> {
        val uid = runCatching { requireUserId(uidOverride) }.getOrElse { return Result.failure(it) }
        if (passphrase.length < 6) {
            return Result.failure(IllegalArgumentException("Enter your backup passphrase (6+ chars)"))
        }
        val path = "users/$uid/vault"
        return try {
            val snap = vaultCol(uid).get().await()
            if (snap.isEmpty) return Result.success(emptyMap())
            val out = mutableMapOf<VaultSecret, String>()
            for (doc in snap.documents) {
                val entry = doc.toObject(EncryptedVaultDoc::class.java) ?: continue
                val secretEnum = VaultSecret.entries.firstOrNull { it.envName == entry.secretName } ?: continue
                val plaintext = PassphraseCrypto.decrypt(
                    EncryptedSecretBlob(
                        ciphertextB64 = entry.ciphertextB64,
                        saltB64 = entry.saltB64,
                        ivB64 = entry.ivB64,
                        iterations = entry.iterations
                    ),
                    passphrase
                )
                out[secretEnum] = plaintext
            }
            Result.success(out)
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, path)
            Result.failure(
                if (e is javax.crypto.AEADBadTagException) {
                    IllegalArgumentException("Incorrect passphrase — could not decrypt saved vault")
                } else e
            )
        }
    }
}
