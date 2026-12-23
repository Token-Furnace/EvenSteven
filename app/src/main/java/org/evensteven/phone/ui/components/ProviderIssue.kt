package org.evensteven.phone.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.json.JSONArray
import org.json.JSONObject

/**
 * One provider-specific issue from the catalogue
 * (docs/provider-issues/provider-issues.json shipped byte-identical as
 * app/src/main/assets/provider_issues.json, provider-neutral: adding an issue
 * is a data row, not new UI). [exactWords] are the provider's own words,
 * byte-exact, never translated.
 */
data class ProviderIssue(
    val id: String,
    val provider: String,
    val whereShows: List<String>,
    val plainText: String,
    val exactWords: List<String>,
    val supportMessage: String,
    val resultsPageAnchor: String?,
    val triggerWhen: String,
    val fallbackNote: String
)

/** Placeholder values that fill [ProviderIssue.supportMessage]. */
data class ProviderIssueFill(
    val whatIdid: String? = null,
    val expected: String? = null,
    val exactlyHappened: String? = null,
    val exactError: String? = null,
    val callIdTimeUtc: String? = null,
    val myNumber: String? = null,
    val otherNumber: String? = null,
    val attachment: String? = null
) {
    fun toPlaceholderMap(): Map<String, String> = buildMap {
        whatIdid?.let { put("what I did", it) }
        expected?.let { put("expected", it) }
        exactlyHappened?.let { put("exactly happened", it) }
        exactError?.let { put("exact error", it) }
        callIdTimeUtc?.let { put("call id/time UTC", it) }
        myNumber?.let { put("my number", it) }
        otherNumber?.let { put("other number", it) }
        attachment?.let { put("attachment type and size", it) }
    }
}

/** Parse the catalogue text (provider_issues.json single source). Pure: no Android. */
fun parseProviderIssues(json: String): List<ProviderIssue> {
    val root = JSONObject(json)
    val out = mutableListOf<ProviderIssue>()
    val issues = root.optJSONArray("issues") ?: return out
    repeat(issues.length()) { i ->
        val row = issues.optJSONObject(i) ?: return@repeat
        out += ProviderIssue(
            id = row.optString("id"),
            provider = row.optString("provider"),
            whereShows = row.optJSONArray("where-shows")?.let(::jsonArrayToList) ?: emptyList(),
            plainText = row.optString("plainText"),
            exactWords = row.optJSONArray("exactWords")?.let(::jsonArrayToList) ?: emptyList(),
            supportMessage = row.optString("supportMessage"),
            resultsPageAnchor = if (row.isNull("resultsPageAnchor")) null else row.optString("resultsPageAnchor").ifEmpty { null },
            triggerWhen = row.optString("triggerWhen"),
            fallbackNote = row.optString("fallbackNote")
        )
    }
    return out
}

private fun jsonArrayToList(array: JSONArray): List<String> {
    val out = mutableListOf<String>()
    repeat(array.length()) { i -> array.optString(i).takeIf { it.isNotEmpty() }?.let { out += it } }
    return out
}

/** Load the shipped catalogue (byte-identical app copy of docs/provider-issues/provider-issues.json); callers remember the result. */
fun loadProviderIssues(context: Context): List<ProviderIssue> =
    runCatching {
        context.assets.open("provider_issues.json").bufferedReader().use { it.readText() }
    }.mapCatching { parseProviderIssues(it) }.getOrDefault(emptyList())

/** Catalogue lookup by id; a missing id is handled: null, never throws. */
fun providerIssueById(issues: List<ProviderIssue>, id: String): ProviderIssue? =
    issues.firstOrNull { it.id == id }

/**
 * Fill the support-message template. {provider} always comes from the row so
 * the template stays provider-neutral; every other {placeholder} present in
 * [fill] is replaced, unfilled placeholders stay verbatim (the user edits them
 * after pasting). Never injects credentials or tokens: only the row's own
 * text plus the caller-supplied fill values.
 */
fun fillSupportMessage(issue: ProviderIssue, fill: ProviderIssueFill): String {
    val values = fill.toPlaceholderMap() + ("provider" to issue.provider)
    var out = issue.supportMessage
    for ((name, value) in values) out = out.replace("{$name}", value)
    return out
}

/** GitHub slug of the provider's results page file: "voip.ms" -> "voipms". */
fun providerResultsSlug(provider: String): String = provider.lowercase().replace(".", "")

fun providerResultsUrl(issue: ProviderIssue): String? {
    val anchor = issue.resultsPageAnchor ?: return null
    return "https://github.com/Token-Furnace/EvenSteven/blob/main/docs/provider-results/${providerResultsSlug(issue.provider)}.md#$anchor"
}

/** UTC stamp shared by provider-issue support messages ("2026-12-21 05:30:00 UTC"). */
object ProviderIssueTime {
    fun utcStamp(utcMs: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date(utcMs))
}

/**
 * Small info button ("i") next to the affected item. TalkBack: the icon's
 * contentDescription is the localized label ([contentDescription]); decorative
 * icons inside stay null. testTag follows the #489 slice A optional-param
 * pattern (provider_issue_* naming).
 */
@Composable
fun ProviderIssueInfoButton(
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    testTag: String? = null
) {
    IconButton(
        onClick = onClick,
        modifier = modifier
            .size(48.dp)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier.testTag("provider_issue_info_button"))
    ) {
        Icon(
            imageVector = Icons.Rounded.Info,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * The provider-issue sheet (spec CORRECTION line 41 order): (1) what happened;
 * (2) the provider's exact words; (3) "This is a <provider> limitation, not
 * EvenSteven"; (4) ready support message box + Copy to clipboard; (5) one
 * text-only line pointing at the provider's customer portal (no link, no
 * portal URL); (6) "See our test results" link where a results page exists.
 * No e-mail intent anywhere.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderIssueSheet(
    issue: ProviderIssue,
    fill: ProviderIssueFill = ProviderIssueFill(),
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val message = remember(issue, fill) { fillSupportMessage(issue, fill) }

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
                .padding(bottom = 28.dp)
        ) {
            // (1) what happened, one or two plain sentences
            Text(
                text = issue.plainText,
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(16.dp))
            // (2) the provider's exact words, byte-exact, never translated
            issue.exactWords.forEachIndexed { index, line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        textDirection = TextDirection.Ltr
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                )
                if (index < issue.exactWords.lastIndex) Spacer(Modifier.height(4.dp))
            }
            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(16.dp))
            // (3) provider limitation, not EvenSteven
            Text(
                text = stringResource(R.string.provider_issue_limitation, issue.provider),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(16.dp))
            // (4) ready support message box + Copy to clipboard. The box shows
            // [message] verbatim and the copy puts exactly [message] on the
            // clipboard: clipboard content byte-equals the shown text.
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            textDirection = TextDirection.Ltr
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    )
                    IconButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.provider_issue_copy), message))
                            Toast.makeText(context, R.string.provider_issue_copied, Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.testTag("provider_issue_copy_button")
                    ) {
                        Icon(
                            Icons.Rounded.ContentCopy,
                            contentDescription = stringResource(R.string.provider_issue_copy),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            // (5) one text-only line: open a support ticket in the provider's
            // customer portal and paste this. TEXT ONLY, no link, no portal URL.
            Text(
                text = stringResource(R.string.provider_issue_portal_line, issue.provider),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(16.dp))
            // (6) "See our test results" link where a results page exists:
            // tap-only ACTION_VIEW browser, privacy-notice precedent.
            val url = providerResultsUrl(issue)
            if (url != null) {
                TextButton(
                    onClick = {
                        val opened = runCatching {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                            true
                        }.getOrDefault(false)
                        if (!opened) {
                            Toast.makeText(context, R.string.privacy_unavailable, Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("provider_issue_test_results_link")
                ) {
                    Text(
                        text = stringResource(R.string.provider_issue_test_results),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

/**
 * The abrupt FAILS-tier dialog for a provider that does not carry video at all
 * (spec L59): the plain sentence, the exact SIP answer we recorded, the
 * provider-limitation line, the support message with Copy to clipboard
 * (primary) and "See test results". No "try anyway" that would risk the call:
 * a started call goes out as audio. Mid-call the call is untouched.
 */
@Composable
fun VideoUnsupportedDialog(
    issue: ProviderIssue,
    fill: ProviderIssueFill = ProviderIssueFill(),
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val message = remember(issue, fill) { fillSupportMessage(issue, fill) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.attachwarn_fails_title, issue.provider)) },
        text = {
            Column {
                Text(text = issue.plainText, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                issue.exactWords.forEachIndexed { index, line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            textDirection = TextDirection.Ltr
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (index < issue.exactWords.lastIndex) Spacer(Modifier.height(4.dp))
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.provider_issue_limitation, issue.provider),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(8.dp))
                val url = providerResultsUrl(issue)
                if (url != null) {
                    TextButton(
                        onClick = {
                            val opened = runCatching {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(intent)
                                true
                            }.getOrDefault(false)
                            if (!opened) {
                                Toast.makeText(context, R.string.privacy_unavailable, Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.testTag("video_not_carried_test_results")
                    ) {
                        Text(text = stringResource(R.string.provider_issue_test_results))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.provider_issue_copy), message))
                    Toast.makeText(context, R.string.provider_issue_copied, Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.testTag("video_not_carried_copy_support")
            ) {
                Text(text = stringResource(R.string.attachwarn_copy_support))
            }
        }
    )
}
