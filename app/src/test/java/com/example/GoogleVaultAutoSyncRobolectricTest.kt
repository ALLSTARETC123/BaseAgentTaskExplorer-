package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.SecureKeyVault
import com.example.core.VaultSecret
import com.example.crypto.EthCrypto
import com.example.crypto.PassphraseCrypto
import com.example.data.AgentDao
import com.example.data.AgentDatabase
import com.example.data.CloudSyncRepository
import com.example.domain.AgentRepository
import com.example.ui.AgentUiState
import com.example.ui.CloudSyncUiState
import com.example.ui.screens.ConfigScreen
import com.example.ui.theme.BaseAgentTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GoogleVaultAutoSyncRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var db: AgentDatabase
    private lateinit var dao: AgentDao
    private lateinit var vault: SecureKeyVault
    private lateinit var repo: AgentRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("baseagent_keystore_vault_v1", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        db = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.agentDao()
        vault = object : SecureKeyVault(context) {
            private val memory = mutableMapOf<VaultSecret, String>()
            override fun putSecret(secret: VaultSecret, rawValue: String): Boolean {
                val trimmed = when (secret) {
                    VaultSecret.SMART_ACCOUNT_ADDRESS,
                    VaultSecret.EXPECTED_OWNER_ADDRESS,
                    VaultSecret.LIQUIDATOR_EXECUTOR_ADDRESS -> com.example.core.ChainConstants.sanitizeEthAddress(rawValue)
                    else -> rawValue.trim()
                }
                if (trimmed.isEmpty()) return removeSecret(secret)
                memory[secret] = trimmed
                return true
            }
            override fun getSecret(secret: VaultSecret): String? = memory[secret]
            override fun removeSecret(secret: VaultSecret): Boolean {
                memory.remove(secret)
                return true
            }
            override fun isSet(secret: VaultSecret): Boolean = !memory[secret].isNullOrBlank()
        }
        repo = AgentRepository(dao, vault)
        runBlocking { repo.ensureSeeded() }
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun googleAccountVaultSecretIsDeterministicPerUidAndScopeAndRoundTripsAllSecrets() {
        val dbScope = "ai-studio-android-baseagen-3ed7640d-5d8f-4f19-b4a1-d94c2e0c4992"
        val aliceKey1 = PassphraseCrypto.deriveGoogleAccountVaultSecret("uid_alice", dbScope)
        val aliceKey2 = PassphraseCrypto.deriveGoogleAccountVaultSecret(" uid_alice ", dbScope)
        val bobKey = PassphraseCrypto.deriveGoogleAccountVaultSecret("uid_bob", dbScope)

        assertEquals(aliceKey1, aliceKey2)
        assertNotEquals(aliceKey1, bobKey)
        assertTrue(aliceKey1.length >= 32)

        val secretPayload = "test_token_roundtrip_value_99"
        val blob = PassphraseCrypto.encrypt(secretPayload, aliceKey1, iterations = 50_000)
        assertEquals(secretPayload, PassphraseCrypto.decrypt(blob, aliceKey2))

        var failedWrongUser = false
        try {
            PassphraseCrypto.decrypt(blob, bobKey)
        } catch (_: Exception) {
            failedWrongUser = true
        }
        assertTrue("Another Google user UID must not decrypt Alice's vault blob", failedWrongUser)
    }

    @Test
    fun sanitizePublicRpcUrlRedactsKeyedUrlsAndKeepsPublicOnes() {
        assertEquals("https://mainnet.base.org", CloudSyncRepository.sanitizePublicRpcUrl("https://mainnet.base.org"))
        assertEquals("", CloudSyncRepository.sanitizePublicRpcUrl("https://example-provider.invalid/v2/secretToken123"))
        assertEquals("", CloudSyncRepository.sanitizePublicRpcUrl("https://rpc.example.com?apiKey=abc"))
        assertEquals("", CloudSyncRepository.sanitizePublicRpcUrl("   "))
    }

    @Test
    fun restoreVaultSecretsSupportsMergeAndOverwriteAndMarksMarketplacesRegistered() = runBlocking {
        val sysPriv = EthCrypto.generateSecp256k1PrivateKeyHex()
        val expectedSysAddr = EthCrypto.deriveEthAddress(sysPriv)

        // Pre-existing local key should be preserved when overwriteExisting = false
        repo.saveSecret(VaultSecret.GITHUB_TOKEN, "ghp_local_keep")

        val restoredCount = repo.restoreVaultSecrets(
            secrets = mapOf(
                VaultSecret.GITHUB_TOKEN to "ghp_cloud_older",
                VaultSecret.SYSTEM_WALLET_PRIVATE_KEY to sysPriv,
                VaultSecret.TOKU_API_KEY to "toku_restored_key",
                VaultSecret.MOLTJOBS_API_KEY to "mj_restored_key",
                VaultSecret.LIQUIDATOR_EXECUTOR_ADDRESS to "0x1111111111111111111111111111111111111111"
            ),
            overwriteExisting = false
        )

        assertEquals(4, restoredCount)
        assertEquals("ghp_local_keep", vault.getSecret(VaultSecret.GITHUB_TOKEN))
        assertEquals("toku_restored_key", vault.getSecret(VaultSecret.TOKU_API_KEY))
        assertEquals(expectedSysAddr.lowercase(), dao.getSettings()?.systemWalletAddress?.lowercase())
        assertEquals("registered", dao.getSourceById("toku_agency")?.identityStatus)
        assertEquals("registered", dao.getSourceById("moltjobs")?.identityStatus)
        assertEquals("0x1111111111111111111111111111111111111111", vault.getLiquidatorExecutorAddress())

        // Explicit restore with overwriteExisting = true updates GITHUB_TOKEN from cloud
        val forced = repo.restoreVaultSecrets(
            secrets = mapOf(VaultSecret.GITHUB_TOKEN to "ghp_cloud_newer"),
            overwriteExisting = true
        )
        assertEquals(1, forced)
        assertEquals("ghp_cloud_newer", vault.getSecret(VaultSecret.GITHUB_TOKEN))
    }

    @Test
    fun configScreenDisplaysGoogleAutoSyncActionsAndOptionalLegacyPassphrase() {
        var syncClicked = false
        var restoreClicked = false

        val state = AgentUiState(
            secretStatuses = mapOf(
                VaultSecret.SYSTEM_WALLET_PRIVATE_KEY to true,
                VaultSecret.TOKU_API_KEY to true
            ),
            cloudSync = CloudSyncUiState(
                signedInEmail = "operator@example.com",
                cloudBackupCount = 2,
                lastSyncStatus = "All 2 key(s) & credentials synced with Google login",
                needsPassphraseRestore = false
            )
        )

        composeRule.setContent {
            BaseAgentTheme {
                ConfigScreen(
                    state = state,
                    onSaveSecret = { _, _ -> },
                    onGenerateEd25519 = {},
                    onGenerateSystemWallet = {},
                    onRefreshSystemWalletBalance = {},
                    onSetFundingMode = {},
                    onBackupVault = {},
                    onRestoreVault = {},
                    onSyncConfigNow = { syncClicked = true },
                    onRestoreFromGoogle = { restoreClicked = true },
                    onSignOut = {},
                    onRegisterBasedAgents = {},
                    onBindBasedAgentsWallet = {},
                    onBindDirectEoa = {},
                    onProvisionMoltJobs = {},
                    onProvisionAgentHansa = {},
                    onProvisionSuperteamAgent = {},
                    onProvisionTokuAgency = {},
                    onProvisionNearMarket = {},
                    onClearCustomBaseRpc = {},
                    onVerifyWallet = {},
                    onRunPaymasterDryRun = {},
                    onToggleSource = { _, _ -> },
                    onEnableAutoPayoutOnly = {},
                    onEnableAllNoKeySources = {},
                    onToggleSetup = { _, _ -> },
                    onSaveSetup = {},
                    onSaveWalletAddresses = { _, _, _, _ -> },
                    onUpdateAgentCard = { _, _, _, _, _ -> }
                )
            }
        }

        composeRule.onNodeWithText("operator@example.com").assertIsDisplayed()
        composeRule.onNodeWithTag("sync_config_button").performClick()
        composeRule.onNodeWithTag("restore_google_vault_button").performClick()
        assertTrue(syncClicked)
        assertTrue(restoreClicked)

        // Legacy passphrase input stays collapsed until user opens optional section
        assertTrue(composeRule.onAllNodesWithTag("vault_passphrase_input").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithTag("toggle_passphrase_section").performClick()
        composeRule.onNodeWithTag("vault_passphrase_input").assertIsDisplayed()
        assertFalse(composeRule.onAllNodesWithTag("restore_vault_button").fetchSemanticsNodes().isEmpty())
    }
}
