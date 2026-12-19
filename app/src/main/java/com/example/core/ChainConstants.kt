package com.example.core

import java.math.BigInteger

object ChainConstants {
    const val NETWORK = "base"
    const val CHAIN_ID = 8453L
    const val CHAIN_ID_HEX = "0x2105"
    const val CAIP2 = "eip155:8453"
    const val DEFAULT_BASE_RPC_URL = "https://mainnet.base.org"

    // Native USDC on Base mainnet (6 decimals)
    const val USDC_ADDRESS = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
    const val USDC_DECIMALS = 6

    // ERC-4337 EntryPoint v0.6 ONLY
    const val ENTRYPOINT_VERSION = "0.6"
    const val ENTRYPOINT_V06_ADDRESS = "0x5FF137D4b0FDCD49DcA30c7CF57E578a026d2789"
    const val EXPECTED_PAYMASTER_ADDRESS = "0x2FAEB0760D4230Ef2aC21496Bb4F0b47D634FD4c"

    // Owner's existing deployed SimpleAccount default sender (overridable in settings)
    const val DEFAULT_SMART_ACCOUNT = "0xce1e6dea28e99ce6b3a23b7206e25105411e806a"

    // Read-only protected contracts — agent NEVER calls, deploys, or modifies them
    const val ARB_EXECUTOR_ADDRESS = "0x59b4663754b90b1019e7a00fd8ad784185b313d6"
    const val DEPLOYMENT_PROXY_ADDRESS = "0x4e59b44847b379578588920ca78fbf26c0b4956c"

    val BLOCKED_INNER_TARGETS = setOf(
        ARB_EXECUTOR_ADDRESS.lowercase(),
        DEPLOYMENT_PROXY_ADDRESS.lowercase()
    )

    // ERC-8004 Base mainnet registries (optional, off by default)
    const val ERC8004_IDENTITY_REGISTRY = "0x8004A169FB4a3325136EB29fA0ceB6D2e539a432"
    const val ERC8004_REPUTATION_REGISTRY = "0x8004BAa17C55a88189AE136b182e5fdA19dE9b63"

    // Verified selectors (Appendix A)
    const val SELECTOR_EXECUTE = "0xb61d27f6"           // decode only, never sent
    const val SELECTOR_EXECUTE_BATCH = "0x18dfb3c7"     // executeBatch(address[],bytes[])
    const val SELECTOR_EXECUTE_BATCH_WITH_VALUES = "0x47e1da2a" // FORBIDDEN
    const val SELECTOR_OWNER = "0x8da5cb5b"             // owner()
    const val SELECTOR_ENTRY_POINT = "0xb0d691fe"       // entryPoint()
    const val SELECTOR_GET_NONCE = "0x35567e1a"         // getNonce(address,uint192)
    const val SELECTOR_ERC20_TRANSFER = "0xa9059cbb"    // transfer(address,uint256)
    const val SELECTOR_ERC20_BALANCE_OF = "0x70a08231"  // balanceOf(address)

    // ERC-20 Transfer(address,address,uint256) topic0
    const val TOPIC_ERC20_TRANSFER = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"

    // Nonce key namespace tag
    const val NONCE_KEY_LABEL = "outbound-task-agent"

    // Gas policy defaults (Appendix A)
    val DEFAULT_CALL_GAS_FLOOR = BigInteger.valueOf(150_000L)
    val DEFAULT_VERIFICATION_GAS_FLOOR = BigInteger.valueOf(250_000L)
    val DEFAULT_PRE_VERIFICATION_GAS_FLOOR = BigInteger.valueOf(100_000L)
    val DEFAULT_CALL_GAS_CEILING = BigInteger.valueOf(7_500_000L)
    val DEFAULT_VERIFICATION_GAS_CEILING = BigInteger.valueOf(500_000L)
    val DEFAULT_PRE_VERIFICATION_GAS_CEILING = BigInteger.valueOf(300_000L)

    const val DEFAULT_MAX_FEE_GWEI = 0.1

    // Gate 1 e-flexbot DEFAULT_CONFIG (zero-capital & quota bounds)
    const val DEFAULT_BOOTSTRAP_TARGET_USD = 2.00 // Unlocks first 1.00 USDC bond at 50% cap
    const val DEFAULT_MAX_OPEN_BOND_RATIO = 0.50
    const val DEFAULT_MIN_MARGIN_PCT = 15.0
    const val DEFAULT_SWEEP_THRESHOLD_USD = 15.00
    const val DEFAULT_BASE_POLL_INTERVAL_SEC = 120
    const val DEFAULT_IDLE_POLL_INTERVAL_SEC = 900
    const val DEFAULT_MAX_LLM_CALLS_PER_HOUR = 12
    const val DEFAULT_CLAIM_ABANDON_WINDOW_PCT = 0.80
    const val DEFAULT_THOMPSON_ALPHA_PRIOR = 1.5
    const val DEFAULT_THOMPSON_BETA_PRIOR = 1.0
    const val DEFAULT_RACE_DECAY_LAMBDA_PER_SEC = 0.002
    const val DEFAULT_MIN_CLAIM_SURVIVAL_PROB = 0.55

    // Zero-LLM deterministic setups (execute without spending LLM_API_KEY / Gemini tokens)
    val DETERMINISTIC_SETUP_IDS = setOf(
        "data_cleanup",
        "format_convert",
        "qa_review",
        "data_extraction"
    )

    // Valid-shaped 65-byte stub ECDSA signature (never all zeros, v=0x1c)
    const val STUB_SIGNATURE_HEX =
        "0xfffffffffffffffffffffffffffffff0000000000000000000000000000000007aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa1c"

    // Reference op summary for side-by-side comparison
    const val REFERENCE_OP_CALL_GAS = "7,500,000"
    const val REFERENCE_OP_VERIFICATION_GAS = "500,000"
    const val REFERENCE_OP_PRE_VERIFICATION_GAS = "225,000"
    const val REFERENCE_OP_MAX_FEE_GWEI = "0.011"
    const val REFERENCE_OP_PRIORITY_FEE_GWEI = "0.001"
    const val REFERENCE_OP_PM_BYTES = 194

    // Marketplace base URLs (verified API hosts)
    const val BASEDAGENTS_BASE_URL = "https://api.basedagents.ai"
    const val BOUNTYBOOK_BASE_URL = "https://api.bountybook.ai"
    const val CLAWLANCER_BASE_URL = "https://clawlancer.ai"
    const val NEAR_MARKET_BASE_URL = "https://market.near.ai"
    const val EXECUTION_MARKET_BASE_URL = "https://api.execution.market"
    const val TASKMARKET_BASE_URL = "https://taskmarket.dev"

    // Zero-key external signal / bounty feeds (manual submit; never fakes Base USDC settlement)
    const val SUPERTEAM_EARN_LISTINGS_URL = "https://earn.superteam.fun/api/listings"
    const val GITHUB_BOUNTIES_URL = "https://api.github.com/search/issues?q=is%3Aissue+is%3Aopen+label%3Abounty&sort=updated&per_page=30"
    const val GITHUB_GOOD_FIRST_TS_URL = "https://api.github.com/search/issues?q=is%3Aissue+is%3Aopen+label%3A%22good+first+issue%22+language%3ATypeScript&sort=updated&per_page=30"
    const val REMOTEOK_API_URL = "https://remoteok.com/api"

    fun isBaseMainnet(network: String?, chainId: Long? = null): Boolean {
        val norm = network?.trim()?.lowercase().orEmpty()
        val networkOk = norm == NETWORK || norm == CAIP2 || norm == "base-mainnet" || norm == "8453"
        val chainOk = chainId == null || chainId == CHAIN_ID
        return networkOk && chainOk
    }

    fun isBaseUsdc(token: String?): Boolean {
        val norm = token?.trim()?.lowercase().orEmpty()
        return norm == USDC_ADDRESS.lowercase() || norm == "usdc"
    }

    fun isValidEthAddress(address: String?): Boolean {
        if (address.isNullOrBlank()) return false
        return Regex("^0x[a-fA-F0-9]{40}$").matches(address.trim())
    }

    fun shortAddress(address: String?): String {
        if (address.isNullOrBlank() || address.length < 12) return address.orEmpty().ifBlank { "unset" }
        return "${address.take(6)}…${address.takeLast(4)}"
    }
}
