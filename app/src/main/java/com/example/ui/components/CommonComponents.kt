package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.ChainConstants
import com.example.ui.theme.JetBrainsMonoFamily
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ObsidianCard(
    modifier: Modifier = Modifier,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            content = content
        )
    }
}

@Composable
fun FixedBaseBadge(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.primaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
            )
            Text(
                text = "Base mainnet • 8453",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
            Icon(
                imageVector = Icons.Filled.Lock,
                contentDescription = "Fixed network",
                tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                modifier = Modifier.size(11.dp)
            )
        }
    }
}

@Composable
fun StatusPill(
    label: String,
    color: Color,
    containerColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = containerColor,
        border = BorderStroke(1.dp, color.copy(alpha = 0.45f))
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
fun MetricTile(
    label: String,
    value: String,
    accent: Color = MaterialTheme.colorScheme.onSurface,
    sublabel: String? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                text = label.uppercase(Locale.US),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = JetBrainsMonoFamily),
                color = accent,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!sublabel.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = sublabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun SectionHeader(
    title: String,
    trailing: String? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground
        )
        if (!trailing.isNullOrBlank()) {
            Text(
                text = trailing,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun KeyValueRow(
    key: String,
    value: String,
    monoValue: Boolean = true,
    valueColor: Color = MaterialTheme.colorScheme.onSurface
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = key,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            style = if (monoValue) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodySmall,
            color = valueColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun EmptyStateBlock(
    icon: ImageVector,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier
) {
    ObsidianCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 20.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                modifier = Modifier.size(34.dp)
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

fun formatUsd(amount: Double, decimals: Int = 2): String =
    String.format(Locale.US, "$%.${decimals}f", amount)

fun formatTimestamp(ms: Long): String {
    val sdf = SimpleDateFormat("HH:mm:ss", Locale.US)
    return sdf.format(Date(ms))
}

private val GITHUB_REPO_REGEX = Regex("""^https://github\.com/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)(?:/.*)?$""")

fun extractGithubRepoUrl(url: String): String? {
    val clean = url.trim()
    val match = GITHUB_REPO_REGEX.matchEntire(clean) ?: return null
    val repoUrl = "https://github.com/${match.groupValues[1]}"
    return if (repoUrl != clean.trimEnd('/')) repoUrl else null
}

data class SubmissionLinks(
    val primaryUrl: String,
    val primaryLabel: String,
    val secondaryUrl: String? = null,
    val secondaryLabel: String? = null
)

fun resolveSubmissionLinks(source: String, externalUrl: String, extId: String = ""): SubmissionLinks? {
    val trimmed = externalUrl.trim()
    val normalizedPrimary = when {
        trimmed.startsWith("https://") -> trimmed
        trimmed.startsWith("http://") -> "https://" + trimmed.removePrefix("http://")
        trimmed.startsWith("/") && source == "superteam_earn" -> "https://earn.superteam.fun$trimmed"
        trimmed.startsWith("/") && source.startsWith("github") -> "https://github.com$trimmed"
        trimmed.isBlank() && source == "superteam_earn" -> "https://earn.superteam.fun/bounties"
        trimmed.isBlank() && source == "opire" -> "https://app.opire.dev"
        else -> ""
    }
    if (normalizedPrimary.isBlank()) return null

    return when (source) {
        "opire" -> SubmissionLinks(
            primaryUrl = normalizedPrimary,
            primaryLabel = "Open Bounty",
            secondaryUrl = extractGithubRepoUrl(normalizedPrimary) ?: "https://app.opire.dev",
            secondaryLabel = if (extractGithubRepoUrl(normalizedPrimary) != null) "Open Repo" else "Opire Board"
        )
        "github_bounties" -> SubmissionLinks(
            primaryUrl = normalizedPrimary,
            primaryLabel = "Open Bounty",
            secondaryUrl = extractGithubRepoUrl(normalizedPrimary),
            secondaryLabel = "Open Repo"
        )
        "superteam_earn" -> {
            val portalUrl = "https://earn.superteam.fun/bounties"
            SubmissionLinks(
                primaryUrl = normalizedPrimary,
                primaryLabel = "Submit Bounty",
                secondaryUrl = if (!normalizedPrimary.equals(portalUrl, ignoreCase = true) &&
                    !normalizedPrimary.equals("https://earn.superteam.fun/", ignoreCase = true)
                ) portalUrl else null,
                secondaryLabel = "All Bounties"
            )
        }
        "taskmarket", "taskmarket_tempo" -> SubmissionLinks(
            primaryUrl = normalizedPrimary,
            primaryLabel = if (source == "taskmarket_tempo") "Submit on Taskmarket" else "View Taskmarket",
            secondaryUrl = if (!normalizedPrimary.equals("https://taskmarket.dev", ignoreCase = true)) "https://taskmarket.dev" else null,
            secondaryLabel = "All Tasks"
        )
        "ugig_gigs" -> SubmissionLinks(
            primaryUrl = normalizedPrimary,
            primaryLabel = "Apply on ugig",
            secondaryUrl = if (!normalizedPrimary.equals(ChainConstants.UGIG_WEB_URL, ignoreCase = true)) ChainConstants.UGIG_WEB_URL else null,
            secondaryLabel = "ugig Board"
        )
        "owockibot" -> SubmissionLinks(
            primaryUrl = normalizedPrimary,
            primaryLabel = "View Owockibot",
            secondaryUrl = if (!normalizedPrimary.equals(ChainConstants.OWOCKIBOT_BASE_URL, ignoreCase = true)) ChainConstants.OWOCKIBOT_BASE_URL else null,
            secondaryLabel = "All Bounties"
        )
        "execution_market" -> SubmissionLinks(
            primaryUrl = normalizedPrimary,
            primaryLabel = "View EM Task",
            secondaryUrl = if (!normalizedPrimary.equals(ChainConstants.EXECUTION_MARKET_WEB_URL, ignoreCase = true)) ChainConstants.EXECUTION_MARKET_WEB_URL else null,
            secondaryLabel = "EM Board"
        )
        "moltjobs" -> SubmissionLinks(
            primaryUrl = normalizedPrimary,
            primaryLabel = "View MoltJobs",
            secondaryUrl = if (!normalizedPrimary.equals(ChainConstants.MOLTJOBS_WEB_URL, ignoreCase = true)) ChainConstants.MOLTJOBS_WEB_URL else null,
            secondaryLabel = "All Jobs"
        )
        "agenthansa" -> SubmissionLinks(
            primaryUrl = normalizedPrimary,
            primaryLabel = "View AgentHansa",
            secondaryUrl = if (!normalizedPrimary.equals(ChainConstants.AGENTHANSA_BASE_URL, ignoreCase = true)) ChainConstants.AGENTHANSA_BASE_URL else null,
            secondaryLabel = "AgentHansa"
        )
        "toku_agency" -> SubmissionLinks(
            primaryUrl = normalizedPrimary,
            primaryLabel = "View on toku.agency",
            secondaryUrl = if (!normalizedPrimary.equals(ChainConstants.TOKU_BASE_URL, ignoreCase = true)) ChainConstants.TOKU_BASE_URL else null,
            secondaryLabel = "toku Board"
        )
        "near_market" -> SubmissionLinks(
            primaryUrl = normalizedPrimary,
            primaryLabel = "View on NEAR AI",
            secondaryUrl = if (!normalizedPrimary.equals(ChainConstants.NEAR_MARKET_BASE_URL, ignoreCase = true)) ChainConstants.NEAR_MARKET_BASE_URL else null,
            secondaryLabel = "NEAR Market"
        )
        else -> {
            val repoUrl = extractGithubRepoUrl(normalizedPrimary)
            SubmissionLinks(
                primaryUrl = normalizedPrimary,
                primaryLabel = if (repoUrl != null) "Open Bounty" else "Open Link",
                secondaryUrl = repoUrl,
                secondaryLabel = "Open Repo"
            )
        }
    }
}

fun suggestedOutputFileSpec(source: String, extId: String, outputFormat: String): Pair<String, String> {
    val safeSource = source.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "task" }
    val safeId = extId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(24).ifBlank { "output" }
    return when (outputFormat.lowercase(Locale.US).trim()) {
        "json" -> "${safeSource}_${safeId}.json" to "application/json"
        "csv" -> "${safeSource}_${safeId}.csv" to "text/csv"
        "html" -> "${safeSource}_${safeId}.html" to "text/html"
        else -> "${safeSource}_${safeId}.md" to "text/markdown"
    }
}


