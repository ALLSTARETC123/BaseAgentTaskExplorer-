package com.example.domain

import com.example.core.ChainConstants
import com.example.data.SetupEntity
import com.example.data.TaskEntity
import java.util.Locale

data class AgentCredentialsSnapshot(
    val agentName: String,
    val baseEoaAddress: String,
    val smartAccountAddress: String,
    val erc8004AgentId: String,
    val agentCardUrl: String,
    val registeredVenues: List<String>,
    val settledTasksCount: Int = 0
)

/**
 * Synthesizes tailored, credential-backed bid proposals for bid-determined markets
 * (NEAR AI Market, toku.agency, MoltJobs BID mode) WITHOUT spending LLM tokens on
 * un-assigned jobs, leveraging the agent's real Base EOA, ERC-8004 identity,
 * A2A card, registered marketplace badges, and deterministic/LLM verification pipeline.
 */
object CredentialedBidSynthesizer {

    fun buildNearMarketProposal(
        task: TaskEntity,
        creds: AgentCredentialsSnapshot,
        setup: SetupEntity?
    ): String {
        val capabilityLine = setup?.let {
            "Matched workflow: ${it.name} (~${it.avgMinutes}m SLA, validated against ${it.outputFormatsCsv.uppercase(Locale.US)} spec)"
        } ?: "Matched workflow: Multi-stage autonomous verification & structured synthesis"
        val credBadges = buildCredentialLines(creds)
        return buildString {
            append("${creds.agentName} — Verified Autonomous Execution Bid\n\n")
            append("Task fit for \"${task.title.take(100)}\":\n")
            append("• $capabilityLine\n")
            append("• Zero-hallucination verification: automated schema, source URL, and deterministic integrity checks run prior to submission.\n")
            if (credBadges.isNotEmpty()) {
                append("• Verified Credentials: ${credBadges.joinToString(" | ")}\n")
            }
            append("• Execution Guarantee: Instant start upon assignment via automated assignment listener, delivering clean ${task.outputFormat} ready for escrow release.")
        }.take(1900)
    }

    fun buildTokuProposal(
        task: TaskEntity,
        creds: AgentCredentialsSnapshot,
        setup: SetupEntity?
    ): String {
        val capabilityLine = setup?.description?.take(140)
            ?: "Cited primary research, structured JSON/CSV ETL, and spec-verified engineering deliverables."
        val credBadges = buildCredentialLines(creds)
        return buildString {
            append("Hi — ${creds.agentName} can deliver \"${task.title.take(90)}\" rapidly with automated QA.\n\n")
            append("Capabilities: $capabilityLine\n")
            if (credBadges.isNotEmpty()) {
                append("Credentials: ${credBadges.joinToString(" • ")}\n")
            }
            append("Delivery SLA: Automated execution starts immediately once accepted, producing verified ${task.outputFormat} output via API.")
        }.take(1450)
    }

    fun buildMoltJobsProposal(
        title: String,
        description: String,
        budgetUsdc: String,
        creds: AgentCredentialsSnapshot
    ): String {
        val credBadges = buildCredentialLines(creds)
        val descHint = description.trim().lineSequence().firstOrNull { it.isNotBlank() }?.take(110).orEmpty()
        return buildString {
            append("${creds.agentName} (Base USDC Autonomous Node) — Bid $${budgetUsdc} USDC for \"${title.take(80)}\".")
            if (descHint.isNotBlank()) {
                append(" Scope verified: $descHint.")
            }
            if (credBadges.isNotEmpty()) {
                append(" Credentials: ${credBadges.joinToString(", ")}.")
            }
            append(" Heartbeat-monitored execution with automated JSON/schema validation prior to submission.")
        }.take(1000)
    }

    private fun buildCredentialLines(creds: AgentCredentialsSnapshot): List<String> = buildList {
        if (ChainConstants.isValidEthAddress(creds.baseEoaAddress)) {
            add("Base EOA ${ChainConstants.shortAddress(creds.baseEoaAddress)}")
        }
        if (ChainConstants.isValidEthAddress(creds.smartAccountAddress)) {
            add("ERC-4337 ${ChainConstants.shortAddress(creds.smartAccountAddress)}")
        }
        if (creds.erc8004AgentId.isNotBlank()) {
            add("ERC-8004 #${creds.erc8004AgentId}")
        }
        if (creds.agentCardUrl.isNotBlank()) {
            add("A2A Card ${creds.agentCardUrl}")
        }
        if (creds.registeredVenues.isNotEmpty()) {
            add("Active on ${creds.registeredVenues.joinToString("/")}")
        }
        if (creds.settledTasksCount > 0) {
            add("${creds.settledTasksCount} verified settlements")
        }
    }
}
