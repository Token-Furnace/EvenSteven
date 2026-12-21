package org.evensteven.phone.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R

/**
 * PROVIDER-REJECT spec CORRECTION: ONE reusable provider-issue presentation.
 *
 * A provider-specific problem (refused call, refused registration, ...) carries
 * [ProviderIssue]; the small info button next to the affected item opens
 * [ProviderIssueSheet] with the six spec items:
 *  (1) what happened, plain sentences;
 *  (2) the provider's exact words (copyable);
 *  (3) "This is a <provider> limitation, not EvenSteven";
 *  (4) a ready support message box with "Copy to clipboard";
 *  (5) "Open a support ticket in your <provider> customer portal and paste this.";
 *  (6) "See our test results" link where a results page exists (none yet).
 *
 * Provider-neutral: [providerName] null (unknown provider) drops every
 * provider-named line; the sheet still shows what happened + exact words +
 * the support message.
 */
data class ProviderIssue(
    val id: String,
    val providerName: String?,
    val exactWords: String,
    @androidx.annotation.StringRes val whatRes: Int,
    @androidx.annotation.StringRes val supportRes: Int,
    val supportPlaceholders: Map<String, String>,
    val resultsAnchor: String? = null
) {
    /** Ready support message, placeholders filled; user's own data shown before copying. */
    fun supportMessage(context: Context): String =
        fillPlaceholders(context.getString(supportRes), supportPlaceholders)
}

/** Pure placeholder fill ({name} -> value); unknown placeholders stay as written. */
internal fun fillPlaceholders(template: String, values: Map<String, String>): String {
    var out = template
    for ((key, value) in values) out = out.replace("{$key}", value)
    return out
}

@Composable
fun ProviderIssueInfoButton(
    issue: ProviderIssue,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    testTag: String? = null
) {
    IconButton(
        onClick = onClick,
        modifier = modifier
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
    ) {
        Icon(
            Icons.Rounded.Info,
            contentDescription = stringResource(R.string.provider_issue_info),
            modifier = Modifier.size(18.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderIssueSheet(
    issue: ProviderIssue,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val supportMessage = remember(issue) { issue.supportMessage(context) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // (1) what happened, one or two plain sentences.
            Text(
                text = stringResource(issue.whatRes),
                style = MaterialTheme.typography.bodyMedium
            )
            // (2) the provider's exact words, copyable.
            Text(
                text = stringResource(R.string.provider_issue_words_header),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = issue.exactWords,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = {
                        copyToClipboard(context, issue.exactWords, R.string.provider_issue_copy_words_cd)
                    }
                ) {
                    Icon(
                        Icons.Rounded.ContentCopy,
                        contentDescription = stringResource(R.string.provider_issue_copy_words_cd),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            // (3) provider limitation line (provider-named; unknown provider omits).
            issue.providerName?.let { provider ->
                Text(
                    text = stringResource(R.string.provider_issue_limitation, provider),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            // (4) ready support message box with Copy to clipboard.
            Text(
                text = stringResource(R.string.provider_issue_support_header),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = supportMessage,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp)
                )
            }
            TextButton(
                onClick = {
                    copyToClipboard(context, supportMessage, R.string.provider_issue_copy_support_cd)
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.provider_issue_copy_button))
            }
            // (5) open a support ticket line (provider-named; unknown provider omits).
            issue.providerName?.let { provider ->
                Text(
                    text = stringResource(R.string.provider_issue_ticket_line, provider),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            // (6) test-results link only where a results page exists (none today).
            issue.resultsAnchor?.let { anchor ->
                TextButton(
                    onClick = { /* results page ACTION_VIEW when a page ships; none yet */ },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.provider_issue_test_results))
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** UTC stamp shared by provider-issue support messages ("2026-12-21 05:30:00 UTC"). */
object ProviderIssueTime {
    fun utcStamp(utcMs: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date(utcMs))
}

private fun copyToClipboard(context: Context, text: String, labelRes: Int) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(context.getString(labelRes), text))
    Toast.makeText(context, R.string.messages_copied, Toast.LENGTH_SHORT).show()
}

/**
 * PROVIDER-REJECT spec CORRECTION item 43: data-driven catalogue of provider
 * issues (assets/provider_issues.json). A row is (id, provider, where it
 * shows, string-resource names for the plain-text and support-message
 * templates, results-page anchor); adding an issue is a row + strings.
 */
data class CatalogueRow(
    val id: String,
    val provider: String,
    val where: String,
    val whatResName: String,
    val supportResName: String,
    val resultsAnchor: String?
)

object ProviderIssueCatalogue {
    fun parse(json: String): List<CatalogueRow> {
        val root = org.json.JSONObject(json)
        val issues = root.optJSONArray("issues") ?: return emptyList()
        val rows = mutableListOf<CatalogueRow>()
        for (i in 0 until issues.length()) {
            val item = issues.getJSONObject(i)
            rows.add(
                CatalogueRow(
                    id = item.optString("id"),
                    provider = item.optString("provider"),
                    where = item.optString("where"),
                    whatResName = item.optString("whatRes"),
                    supportResName = item.optString("supportRes"),
                    resultsAnchor = item.optString("resultsAnchor").ifBlank { null }
                )
            )
        }
        return rows
    }

    fun rowById(rows: List<CatalogueRow>, id: String): CatalogueRow? = rows.firstOrNull { it.id == id }

    /** Loads the shipped catalogue from assets; a missing/unreadable file yields empty (callers fall back to plain surfaces). */
    fun load(context: Context): List<CatalogueRow> = runCatching {
        context.assets.open("provider_issues.json").bufferedReader().use { it.readText() }
    }.mapCatching { parse(it) }.getOrDefault(emptyList())
}

/** Res-name -> @StringRes for the catalogue's template references (data row + string). */
object IssueRows {
    private val WHAT = mapOf(
        "provider_issue_call_refused_what" to R.string.provider_issue_call_refused_what,
        "provider_issue_video_redial_what" to R.string.provider_issue_video_redial_what,
        "provider_issue_registration_what" to R.string.provider_issue_registration_what
    )
    private val SUPPORT = mapOf(
        "provider_issue_call_refused_support" to R.string.provider_issue_call_refused_support,
        "provider_issue_registration_support" to R.string.provider_issue_registration_support
    )
    fun whatRes(name: String): Int = WHAT[name] ?: R.string.provider_issue_call_refused_what
    fun supportRes(name: String): Int = SUPPORT[name] ?: R.string.provider_issue_call_refused_support
}
