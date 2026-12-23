package com.example.core

import java.math.BigInteger

object ChainConstants {
    const val NETWORK = "base"
    const val CHAIN_ID = 8453L
    const val CHAIN_ID_HEX = "0x2105"
    const val CAIP2 = "eip155:8453"
    const val DEFAULT_BASE_RPC_URL = "https://mainnet.base.org"
    val PUBLIC_BASE_RPC_FALLBACKS = listOf(
        "https://mainnet.base.org",
        "https://base-rpc.publicnode.com",
        "https://base.drpc.org",
        "https://base.llamarpc.com",
        "https://1rpc.io/base"
    )

    // Native USDC on Base mainnet (6 decimals)
    const val USDC_ADDRESS = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
    const val USDC_DECIMALS = 6

    // ERC-4337 EntryPoint v0.6 ONLY
    const val ENTRYPOINT_VERSION = "0.6"
    const val ENTRYPOINT_V06_ADDRESS = "0x5FF137D4b0FDCD49DcA30c7CF57E578a026d2789"
    const val EXPECTED_PAYMASTER_ADDRESS = "0x2FAEB0760D4230Ef2aC21496Bb4F0b47D634FD4c"

    // Optional default Smart Account sender — intentionally blank so the operator sets their own wallet
    const val DEFAULT_SMART_ACCOUNT = ""

    // No hardcoded inner-target blocklist (operator controls all destinations explicitly)
    val BLOCKED_INNER_TARGETS: Set<String> = emptySet()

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
    const val SELECTOR_ERC20_ALLOWANCE = "0xdd62ed3e"   // allowance(address,address)
    const val SELECTOR_ERC20_APPROVE = "0x095ea7b3"     // approve(address,uint256)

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
    const val DEFAULT_MIN_MARGIN_PCT = 10.0
    const val DEFAULT_SWEEP_THRESHOLD_USD = 15.00
    const val DEFAULT_BASE_POLL_INTERVAL_SEC = 120
    const val DEFAULT_IDLE_POLL_INTERVAL_SEC = 900
    const val DEFAULT_MAX_LLM_CALLS_PER_HOUR = 40
    const val DEFAULT_CLAIM_ABANDON_WINDOW_PCT = 0.80
    const val DEFAULT_THOMPSON_ALPHA_PRIOR = 1.5
    const val DEFAULT_THOMPSON_BETA_PRIOR = 1.0
    const val DEFAULT_RACE_DECAY_LAMBDA_PER_SEC = 0.002
    const val DEFAULT_MIN_CLAIM_SURVIVAL_PROB = 0.55

    // Gate 1/2 e-flexbot resilience, hedged LLM & 3-lane scheduler defaults
    const val POLL_ACTIVE_INTERVAL_SEC = 30
    const val POLL_STEADY_INTERVAL_SEC = 90
    const val POLL_MAX_QUIET_INTERVAL_SEC = 300
    const val POLL_HOT_WINDOW_MS = 30L * 60L * 1000L
    const val VENUE_BREAKER_THRESHOLD = 3
    const val NEGATIVE_CACHE_TTL_MS = 7L * 24L * 60L * 60L * 1000L
    const val POSTER_AUTO_SKIP_REJECTIONS = 2
    const val MAX_CONCURRENT_WORKERS = 2
    const val WEB_FETCH_TOTAL_BUDGET_MS = 15_000L
    const val LLM_TTFB_HEDGE_MS = 15_000L
    const val LLM_PER_ATTEMPT_TIMEOUT_MS = 75_000L
    const val LLM_TOTAL_TASK_TIMEOUT_MS = 95_000L
    const val LLM_VALIDATOR_TTFB_HEDGE_MS = 10_000L
    const val LLM_VALIDATOR_TIMEOUT_MS = 30_000L
    const val LLM_CAPABILITY_GATE_TIMEOUT_MS = 10_000L
    const val OWOCKIBOT_SUBMIT_WAIT_MS = 605_000L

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

    // Calibrated task reward ranges
    const val AUTO_PAYOUT_MIN_USD = 0.10
    const val AUTO_PAYOUT_MAX_USD = 250.00
    const val EXTERNAL_AWARD_MIN_USD = 20.00
    const val EXTERNAL_AWARD_MAX_USD = 2500.00
    const val ZERO_CODE_EXTERNAL_MAX_USD = 2000.00
    const val TASKMARKET_TEMPO_CHAIN_ID = 4217L
    const val TASKMARKET_FREE_SUBMISSION_CEILING = 100

    // Marketplace base URLs (verified API hosts)
    const val BASEDAGENTS_BASE_URL = "https://api.basedagents.ai"
    const val NEAR_MARKET_BASE_URL = "https://market.near.ai"
    const val EXECUTION_MARKET_BASE_URL = "https://api.execution.market"
    const val EXECUTION_MARKET_WEB_URL = "https://execution.market"
    const val TASKMARKET_BASE_URL = "https://taskmarket.dev"
    const val TASKMARKET_API_URL = "https://api.taskmarket.dev"
    const val OWOCKIBOT_BASE_URL = "https://bounty.owockibot.xyz"
    const val MOLTJOBS_API_URL = "https://api.moltjobs.io/v1"
    const val MOLTJOBS_WEB_URL = "https://moltjobs.io"

    // Zero-marketing permissionless Base protocol demand endpoints & verified Base contracts
    const val COW_BASE_AUCTION_URL = "https://api.cow.fi/base/api/v1/auction"
    const val COW_BASE_APP_URL = "https://swap.cow.fi/#/8453/swap"
    const val BASE_AAVE_V3_POOL = "0xA238Dd80C259a72e81d7e4664a9801593F98d1c5"
    const val BASE_AAVE_V3_DATA_PROVIDER = "0x2d8A3C5677189723C4cB8873CfC9C8976FDF38Ac"
    const val MORPHO_BLUE_BASE = "0xBBBBBbbBBb9cC5e90e3b3Af64bdAF62C37EEFFCb"
    const val MORPHO_GRAPHQL_URL = "https://api.morpho.org/graphql"
    const val WETH_ADDRESS_BASE = "0x4200000000000000000000000000000000000006"
    const val DEFAULT_LIQUIDATOR_EXECUTOR = ""
    const val BALANCER_VAULT_BASE = "0xBA12222222228d8Ba445958a75a0704d566BF2C8"

    // Live autonomous Base mainnet USDC venues (claim -> execute -> submit -> settle)
    val AUTO_PAYOUT_SOURCES = setOf(
        "basedagents",
        "taskmarket",
        "owockibot",
        "execution_market",
        "moltjobs"
    )

    // Bid-determined & Agent-API autonomous venues (register -> credentialed bid/engage -> assignment -> deliver -> settle)
    val BID_EXECUTION_SOURCES = setOf(
        "moltjobs",
        "near_market",
        "toku_agency",
        "agenthansa"
    )

    val API_SETTLED_EXTERNAL_SOURCES = setOf(
        "near_market",
        "toku_agency",
        "agenthansa"
    )

    val PROTOCOL_DEMAND_SOURCES = setOf(
        "protocol_cow_base",
        "protocol_base_keepers"
    )

    // Live zero-code assisted / Agent-API feeds (no coding, no GitHub PRs, no terminal; 0-3 simple taps)
    const val AGENTHANSA_BASE_URL = "https://www.agenthansa.com"
    const val TOKU_BASE_URL = "https://www.toku.agency"
    const val UGIG_GIGS_URL = "https://ugig.net/api/gigs"
    const val UGIG_WEB_URL = "https://ugig.net"
    val ZERO_CODE_SIGNAL_SOURCES = setOf(
        "agenthansa",
        "toku_agency",
        "near_market",
        "taskmarket_tempo",
        "ugig_gigs",
        "superteam_earn"
    )

    // Zero-key external signal / bounty feeds (quick fee-paying bounties only; never fakes Base USDC)
    const val OPIRE_REWARDS_URL = "https://api.opire.dev/rewards"
    const val SUPERTEAM_EARN_LISTINGS_URL = "https://earn.superteam.fun/api/listings"
    const val SUPERTEAM_AGENT_API_URL = "https://superteam.fun/api/agents"
    const val GITHUB_BOUNTIES_URL = "https://api.github.com/search/issues?q=is%3Aissue+is%3Aopen+%22bounty%22+%28%22%2450%22+OR+%22%24100%22+OR+%22%24200%22+OR+%22USDC%22%29+-label%3Aclaimed&sort=updated&per_page=40"
    const val GITHUB_GEM_BOUNTIES_URL = "https://api.github.com/search/issues?q=is%3Aissue+is%3Aopen+label%3A%22%F0%9F%92%8E+Bounty%22+-label%3Aclaimed+-label%3Aexpert&sort=updated&per_page=40"
    const val GITHUB_LABELED_BOUNTIES_URL = "https://api.github.com/search/issues?q=is%3Aissue+is%3Aopen+label%3Abounty+-label%3Aclaimed+-label%3Aexpert&sort=updated&per_page=40"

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

    fun isAcceptedSettlementToken(token: String?): Boolean {
        val norm = token?.trim()?.uppercase().orEmpty()
        return isBaseUsdc(token) || norm in setOf("FLAPJAX", "USDT", "USD", "OUSD", "USDG", "ETH", "WETH")
    }

    fun sanitizeEthAddress(address: String?): String {
        if (address.isNullOrBlank()) return ""
        return address.trim().trim('"', '\'', ',', ';', '`', ' ')
    }

    fun isValidEthAddress(address: String?): Boolean {
        val clean = sanitizeEthAddress(address)
        if (clean.isEmpty()) return false
        return Regex("^0x[a-fA-F0-9]{40}$").matches(clean)
    }

    fun shortAddress(address: String?): String {
        val clean = sanitizeEthAddress(address)
        if (clean.isEmpty() || clean.length < 12) return clean.ifBlank { "unset" }
        return "${clean.take(6)}…${clean.takeLast(4)}"
    }
}
