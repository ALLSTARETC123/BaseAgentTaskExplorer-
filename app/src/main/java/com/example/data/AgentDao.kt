package com.example.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface AgentDao {
    // Settings
    @Query("SELECT * FROM settings WHERE id = 1")
    fun observeSettings(): Flow<SettingsEntity?>

    @Query("SELECT * FROM settings WHERE id = 1")
    suspend fun getSettings(): SettingsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSettings(settings: SettingsEntity)

    // Tasks
    @Query("SELECT * FROM tasks ORDER BY score DESC, discoveredAt DESC")
    fun observeAllTasks(): Flow<List<TaskEntity>>

    @Query("SELECT * FROM tasks ORDER BY score DESC, discoveredAt DESC")
    suspend fun getAllTasksList(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE state IN (:states) ORDER BY score DESC, deadlineAt ASC")
    fun observeTasksByStates(states: List<String>): Flow<List<TaskEntity>>

    @Query("SELECT * FROM tasks WHERE state = :state ORDER BY updatedAt DESC")
    fun observeTasksByState(state: String): Flow<List<TaskEntity>>

    @Query("SELECT * FROM tasks WHERE id = :id")
    suspend fun getTaskById(id: String): TaskEntity?

    @Query("SELECT * FROM tasks WHERE source = :source AND extId = :extId LIMIT 1")
    suspend fun getTaskByExternalId(source: String, extId: String): TaskEntity?

    @Query("SELECT * FROM tasks WHERE state IN ('queued') ORDER BY score DESC, deadlineAt ASC LIMIT :limit")
    suspend fun getTopQueuedTasks(limit: Int): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE state IN ('claimed', 'working', 'validating', 'revision_requested', 'delivering') ORDER BY updatedAt ASC")
    suspend fun getActiveWorkTasks(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE state IN ('claimed', 'revision_requested') ORDER BY updatedAt ASC LIMIT 1")
    suspend fun getNextTaskReadyForWorker(): TaskEntity?

    @Query("SELECT * FROM tasks WHERE state IN ('claimed', 'revision_requested') AND retryCount < 3 AND source IN ('basedagents', 'taskmarket', 'owockibot', 'execution_market', 'moltjobs', 'near_market', 'toku_agency', 'agenthansa') AND (validationSummary IS NULL OR validationSummary NOT LIKE 'AWAIT_ASSIGNMENT:%') ORDER BY feeAmountUsd DESC, updatedAt ASC LIMIT 1")
    suspend fun getNextAutoSettleTaskReadyForWorker(): TaskEntity?

    @Query("SELECT * FROM tasks WHERE state IN ('claimed', 'revision_requested') AND retryCount < 3 AND source IN ('basedagents', 'taskmarket', 'owockibot', 'execution_market', 'moltjobs', 'near_market', 'toku_agency', 'agenthansa') AND (validationSummary IS NULL OR validationSummary NOT LIKE 'AWAIT_ASSIGNMENT:%') ORDER BY feeAmountUsd DESC, updatedAt ASC LIMIT :limit")
    suspend fun getAutoSettleTasksReadyForWorker(limit: Int = 5): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE state = 'claimed' AND retryCount >= 3 AND source IN ('basedagents', 'taskmarket', 'owockibot', 'execution_market', 'moltjobs', 'near_market', 'toku_agency', 'agenthansa')")
    suspend fun getRetryExhaustedClaimedAutoTasks(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE state IN ('claimed', 'revision_requested') AND retryCount < 3 AND source IN ('opire', 'github_bounties') ORDER BY CASE WHEN source = 'opire' THEN 0 ELSE 1 END, feeAmountUsd DESC, updatedAt ASC LIMIT :limit")
    suspend fun getClaimedGitHubTasksReadyForWorker(limit: Int = 2): List<TaskEntity>

    @Query("SELECT COUNT(*) FROM tasks WHERE source IN ('opire', 'github_bounties') AND state IN ('claimed', 'working', 'validating')")
    suspend fun countActiveGitHubBountyTasks(): Int

    @Query("SELECT * FROM tasks WHERE state = 'claimed' AND source IN ('basedagents', 'taskmarket', 'owockibot', 'execution_market', 'moltjobs', 'near_market', 'toku_agency', 'agenthansa')")
    suspend fun getClaimedAutoTasks(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE state IN ('claimed', 'queued') AND source IN ('basedagents', 'taskmarket', 'owockibot', 'execution_market', 'moltjobs', 'near_market', 'toku_agency', 'agenthansa')")
    suspend fun getClaimedOrQueuedAutoTasks(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE source IN ('basedagents', 'taskmarket', 'owockibot', 'execution_market', 'moltjobs', 'near_market', 'toku_agency', 'agenthansa') AND state = 'rejected' AND rejectReason LIKE :prefix")
    suspend fun getRejectedAutoTasksByReasonPrefix(prefix: String): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE source IN ('basedagents', 'taskmarket', 'owockibot', 'execution_market', 'moltjobs', 'near_market', 'toku_agency', 'agenthansa') AND state = 'rejected'")
    suspend fun getAllRejectedAutoTasks(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE state IN ('claiming', 'working', 'validating') AND source IN ('basedagents', 'taskmarket', 'owockibot', 'execution_market', 'moltjobs', 'near_market', 'toku_agency', 'agenthansa')")
    suspend fun getStuckInProgressAutoTasks(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE state = 'delivering' AND source IN ('basedagents', 'taskmarket', 'owockibot', 'execution_market', 'moltjobs', 'near_market', 'toku_agency', 'agenthansa', 'superteam_earn') AND workOutput IS NOT NULL ORDER BY updatedAt ASC")
    suspend fun getTasksPendingRedelivery(): List<TaskEntity>

    @Query("DELETE FROM tasks WHERE extId LIKE 'idx_%' AND state IN ('discovered', 'queued', 'rejected')")
    suspend fun deleteMalformedIndexedTasks()

    @Query("DELETE FROM tasks WHERE source IN ('github_bounties', 'opire') AND state = 'discovered' AND (feeAmountUsd < :minUsd OR feeAmountUsd > :maxUsd)")
    suspend fun purgeOutOfRangeExternalSignals(minUsd: Double, maxUsd: Double)

    @Query("DELETE FROM tasks WHERE source IN ('github_bounties', 'superteam_earn', 'opire', 'taskmarket_tempo', 'ugig_gigs', 'agenthansa', 'toku_agency', 'near_market', 'protocol_cow_base', 'protocol_base_keepers', 'remoteok', 'github_good_first_ts') AND state = 'discovered'")
    suspend fun clearDiscoveredExternalSignals()

    @Query("SELECT * FROM tasks WHERE source IN ('github_bounties', 'superteam_earn', 'opire', 'taskmarket_tempo', 'ugig_gigs', 'agenthansa', 'toku_agency', 'near_market', 'protocol_cow_base', 'protocol_base_keepers', 'remoteok', 'github_good_first_ts') AND state = 'discovered'")
    suspend fun getDiscoveredExternalSignals(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE source = :source AND state = 'discovered' ORDER BY feeAmountUsd DESC, discoveredAt DESC")
    suspend fun getDiscoveredTasksForSource(source: String): List<TaskEntity>

    @Query("DELETE FROM tasks WHERE source IN ('github_bounties', 'superteam_earn', 'opire', 'taskmarket_tempo', 'ugig_gigs', 'agenthansa', 'toku_agency', 'near_market', 'protocol_cow_base', 'protocol_base_keepers', 'remoteok', 'github_good_first_ts') AND state != 'settled'")
    suspend fun deleteAllUnsettledExternalTasks()

    @Query("DELETE FROM tasks WHERE source = 'protocol_base_keepers' AND state != 'settled'")
    suspend fun deleteUnsettledKeeperDrafts()

    @Query("SELECT * FROM tasks WHERE source IN ('basedagents', 'taskmarket', 'owockibot', 'execution_market', 'moltjobs', 'near_market', 'toku_agency', 'agenthansa') AND state = 'delivered'")
    suspend fun getDeliveredAutoTasks(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE source IN ('basedagents', 'taskmarket', 'owockibot', 'execution_market', 'moltjobs', 'near_market', 'toku_agency', 'agenthansa') AND state = 'rejected' AND rejectReason = 'heavy_multi_day_spec'")
    suspend fun getStaleHeavyRejectedAutoTasks(): List<TaskEntity>

    @Query("DELETE FROM tasks WHERE source = 'local_manual'")
    suspend fun deleteLocalTestTasks()

    @Query("DELETE FROM tasks WHERE id = :id")
    suspend fun deleteTaskById(id: String)

    @Query("SELECT * FROM tasks WHERE state IN ('delivered', 'accepted', 'accepted_unpaid')")
    suspend fun getDeliveredOrUnpaidTasks(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE state = 'accepted_unpaid'")
    suspend fun getUnpaidAcceptedTasks(): List<TaskEntity>

    @Query("SELECT COUNT(*) FROM tasks WHERE state = 'settled' AND matchedSetupId = :setupId")
    suspend fun countSettledForSetup(setupId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(task: TaskEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTasks(tasks: List<TaskEntity>)

    // Claims
    @Query("SELECT * FROM claims ORDER BY claimedAt DESC")
    fun observeClaims(): Flow<List<ClaimEntity>>

    @Query("SELECT COALESCE(SUM(bondAmountUsd), 0.0) FROM claims WHERE bondStatus = 'open'")
    suspend fun getOpenBondsTotalUsd(): Double

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertClaim(claim: ClaimEntity)

    // Runs
    @Query("SELECT * FROM runs ORDER BY startedAt DESC LIMIT 100")
    fun observeRuns(): Flow<List<RunEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRun(run: RunEntity)

    @Query("SELECT COUNT(*) FROM runs WHERE modelName != 'deterministic_0llm' AND startedAt >= :sinceMs")
    suspend fun countLlmRunsSince(sinceMs: Long): Int

    @Query("SELECT COUNT(*) FROM runs WHERE modelName != 'deterministic_0llm' AND startedAt >= :sinceMs")
    fun observeLlmRunsSince(sinceMs: Long): Flow<Int>

    // Deliveries
    @Query("SELECT * FROM deliveries ORDER BY submittedAt DESC LIMIT 100")
    fun observeDeliveries(): Flow<List<DeliveryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDelivery(delivery: DeliveryEntity)

    // Payments
    @Query("SELECT * FROM payments ORDER BY createdAt DESC")
    fun observePayments(): Flow<List<PaymentEntity>>

    @Query("SELECT COALESCE(SUM(amountUsd), 0.0) FROM payments WHERE direction = 'in' AND status = 'settled'")
    suspend fun getTotalIncomingSettledUsd(): Double

    @Query("SELECT COALESCE(SUM(amountUsd), 0.0) FROM payments WHERE direction = 'out' AND status IN ('settled', 'pending') AND purpose != 'sweep'")
    suspend fun getTotalOutgoingSpentUsd(): Double

    @Query("SELECT COALESCE(SUM(amountUsd), 0.0) FROM payments WHERE purpose = 'sweep' AND status = 'settled'")
    suspend fun getTotalSweptUsd(): Double

    @Query("SELECT COALESCE(SUM(amountUsd), 0.0) FROM payments WHERE direction = 'in' AND status = 'settled' AND UPPER(token) = 'USDC' AND LOWER(network) IN ('base', 'eip155:8453', 'base-mainnet', '8453')")
    suspend fun getBaseUsdcIncomingSettledUsd(): Double

    @Query("SELECT COALESCE(SUM(amountUsd), 0.0) FROM payments WHERE direction = 'out' AND status IN ('settled', 'pending') AND purpose != 'sweep' AND UPPER(token) = 'USDC' AND LOWER(network) IN ('base', 'eip155:8453', 'base-mainnet', '8453')")
    suspend fun getBaseUsdcOutgoingSpentUsd(): Double

    @Query("SELECT COALESCE(SUM(amountUsd), 0.0) FROM payments WHERE purpose = 'sweep' AND status = 'settled' AND UPPER(token) = 'USDC'")
    suspend fun getBaseUsdcSweptUsd(): Double

    @Query("SELECT COALESCE(SUM(amountUsd), 0.0) FROM payments WHERE direction = 'in' AND status = 'settled' AND createdAt >= :sinceMs")
    suspend fun getIncomingSettledSince(sinceMs: Long): Double

    @Query("SELECT * FROM payments WHERE taskId = :taskId LIMIT 1")
    suspend fun getPaymentByTaskId(taskId: String): PaymentEntity?

    @Query("SELECT * FROM payments ORDER BY createdAt DESC")
    suspend fun getAllPaymentsList(): List<PaymentEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPayment(payment: PaymentEntity)

    // Sweeps
    @Query("SELECT * FROM sweeps ORDER BY createdAt DESC")
    fun observeSweeps(): Flow<List<SweepEntity>>

    @Query("SELECT MAX(createdAt) FROM sweeps WHERE status = 'settled'")
    suspend fun getLastSettledSweepTime(): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSweep(sweep: SweepEntity)

    // UserOperations
    @Query("SELECT * FROM user_operations ORDER BY createdAt DESC LIMIT 100")
    fun observeUserOps(): Flow<List<UserOperationEntity>>

    @Query("SELECT COALESCE(SUM(sponsoredCostUsd), 0.0) FROM user_operations WHERE sponsored = 1 AND createdAt >= :sinceMs AND status IN ('sent', 'confirmed')")
    suspend fun getSponsoredCostSince(sinceMs: Long): Double

    @Query("SELECT COUNT(*) FROM user_operations WHERE status = 'sponsorship_refused'")
    fun observeRefusedUserOpCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUserOp(op: UserOperationEntity)

    // Setups
    @Query("SELECT * FROM setups ORDER BY id ASC")
    fun observeSetups(): Flow<List<SetupEntity>>

    @Query("SELECT * FROM setups ORDER BY id ASC")
    suspend fun getSetups(): List<SetupEntity>

    @Query("SELECT * FROM setups WHERE enabled = 1 ORDER BY id ASC")
    suspend fun getEnabledSetups(): List<SetupEntity>

    @Query("SELECT * FROM setups WHERE id = :id")
    suspend fun getSetupById(id: String): SetupEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSetupsIgnore(setups: List<SetupEntity>)

    @Update
    suspend fun updateSetup(setup: SetupEntity)

    // Posters
    @Query("SELECT * FROM posters WHERE `key` = :key")
    suspend fun getPoster(key: String): PosterEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPoster(poster: PosterEntity)

    // Identities
    @Query("SELECT * FROM identities ORDER BY source ASC")
    fun observeIdentities(): Flow<List<IdentityEntity>>

    @Query("SELECT * FROM identities WHERE source = :source LIMIT 1")
    suspend fun getIdentityForSource(source: String): IdentityEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertIdentity(identity: IdentityEntity)

    // Source configs
    @Query("SELECT * FROM source_configs ORDER BY id ASC")
    fun observeSources(): Flow<List<SourceConfigEntity>>

    @Query("SELECT * FROM source_configs")
    suspend fun getSources(): List<SourceConfigEntity>

    @Query("SELECT * FROM source_configs WHERE id = :id")
    suspend fun getSourceById(id: String): SourceConfigEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSourcesIgnore(sources: List<SourceConfigEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSource(source: SourceConfigEntity)

    @Query("DELETE FROM source_configs WHERE id IN ('clawlancer', 'bountybook', 'remoteok', 'github_good_first_ts')")
    suspend fun deleteRemovedSources()

    @Query("DELETE FROM tasks WHERE source IN ('clawlancer', 'bountybook', 'remoteok', 'github_good_first_ts')")
    suspend fun deleteRemovedSourceTasks()

    @Query("DELETE FROM identities WHERE source IN ('clawlancer', 'bountybook', 'remoteok', 'github_good_first_ts')")
    suspend fun deleteRemovedIdentities()

    // Activity Log (last 50 on Overview)
    @Query("SELECT * FROM activity_log ORDER BY time DESC, id DESC LIMIT 50")
    fun observeRecentActivity(): Flow<List<ActivityLogEntity>>

    @Query("SELECT * FROM activity_log ORDER BY time DESC, id DESC LIMIT 200")
    fun observeAllActivity(): Flow<List<ActivityLogEntity>>

    @Insert
    suspend fun insertActivity(entry: ActivityLogEntity)

    @Query("DELETE FROM activity_log WHERE id NOT IN (SELECT id FROM activity_log ORDER BY time DESC, id DESC LIMIT 500)")
    suspend fun pruneActivityLog()
}
