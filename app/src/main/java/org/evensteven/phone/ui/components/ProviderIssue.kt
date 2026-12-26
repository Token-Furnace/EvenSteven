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
 * byte-exact, never translated. [provider] is empty when it is not known.
 * [isLimitation]: the provider cannot do this at all; else it refused this one.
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
    val fallbackNote: String,
    val isLimitation: Boolean = true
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

private val PLACEHOLDER = Regex("\\{([^{}]+)\\}")
private val SENTENCE_END = Regex("(?<=[.?!]) ")

/**
 * Fill the support-message template. {provider} always comes from the row so
 * the template stays provider-neutral ("provider" when it is not known). A
 * sentence or "label: value" part whose value is missing is left out, so the
 * text never holds an unfilled {placeholder}. Only the template is searched,
 * never the values: the provider's words stay as they are. Never injects
 * credentials or tokens: only the row's own text plus the caller-supplied values.
 *
 * Unknown {placeholders} (not in the known set) are left verbatim so an
 * already-final message that happens to contain braces is not mangled.
 */
fun fillSupportMessage(issue: ProviderIssue, fill: ProviderIssueFill): String {
    val values = fill.toPlaceholderMap() + ("provider" to issue.provider.ifBlank { "provider" })
    val known = values.keys
    fun fillPart(part: String): String? {
        // Drop a part only when it references a known placeholder that has no value.
        // (Unknown names are left verbatim below.)
        if (PLACEHOLDER.findAll(part).any { val k = it.groupValues[1]; k in KNOWN_TEMPLATE_KEYS && k !in values }) return null
        return PLACEHOLDER.replace(part) { m ->
            val k = m.groupValues[1]
            if (k in known) values.getValue(k) else m.value
        }
    }
    return issue.supportMessage.split("\n").mapNotNull { line ->
        line.split(" — ").mapNotNull { part ->
            part.split(SENTENCE_END).mapNotNull(::fillPart).takeIf { it.isNotEmpty() }?.joinToString(" ")
        }.takeIf { it.isNotEmpty() }?.joinToString(" — ")
    }.joinToString("\n")
}

private val KNOWN_TEMPLATE_KEYS = setOf(
    "what I did", "expected", "exactly happened", "exact error",
    "call id/time UTC", "my number", "other number", "attachment type and size", "provider"
)

/**
 * True when [shown] carries this refusal's words. The call surfaces show the
 * code and the phrase apart ("SIP 488", "Not Acceptable Here"), the refusal
 * has them together ("488 Not Acceptable Here").
 *
 * Both sides are normalised (whitespace collapsed/trimmed, bounded like the
 * on-screen SIP text) before comparing, so a provider phrase that differs only
 * by leading/trailing space, control chars, or length from the bounded display
 * still gates the info button. The sheet keeps the provider's exact words.
 */
fun refusalWordsShown(issue: ProviderIssue, shown: String): Boolean {
    val shownNorm = collapseRefusalText(shown)
    return issue.exactWords.isNotEmpty() && issue.exactWords.all { raw ->
        val words = collapseRefusalText(raw)
        val code = words.substringBefore(' ')
        val phrase = boundedRefusalPhrase(raw)
        val boundedWords = if (phrase.isEmpty()) code else "$code $phrase"
        boundedWords in shownNorm || (code.length == 3 && code.all(Char::isDigit) &&
            Regex("\\bSIP $code\\b").containsMatchIn(shownNorm) && phrase.isNotEmpty() && phrase in shownNorm)
    }
}

/** Collapse whitespace/control runs to single spaces and trim. No length bound: callers pass prefixed banners. */
private fun collapseRefusalText(text: String): String =
    text.replace(Regex("""[\p{Cntrl}\s\u2028\u2029\u202A-\u202E\u2066-\u2069]+"""), " ").trim()

/**
 * The phrase of [raw] as the call surfaces show it: bounded exactly like
 * SipCallTransitions.boundedSipText (unsafe chars to spaces, trim, cut at
 * 120 code points), then whitespace-collapsed for comparison. Bounding the
 * phrase itself (not the prefixed shown string) keeps long phrases matching.
 */
private fun boundedRefusalPhrase(raw: String): String =
    collapseRefusalText(boundedSipTextLike(Regex("""(?s)^\S+\s+(.*)$""").find(raw.trim())?.groupValues?.get(1).orEmpty()))

private fun boundedSipTextLike(text: String): String {
    val clean = text.replace(Regex("""[\p{Cntrl}\u2028\u2029\u202A-\u202E\u2066-\u2069]"""), " ").trim()
    if (clean.codePointCount(0, clean.length) <= 120) return clean
    return clean.substring(0, clean.offsetByCodePoints(0, 120))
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
    onDismiss: () -> Unit,
    /** When non-null, this already-final text is shown/copied as-is (no template fill). */
    finalMessage: String? = null
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val message = remember(issue, fill, finalMessage) { finalMessage ?: fillSupportMessage(issue, fill) }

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
            // (1) what happened, one or two plain sentences (left out when the cause is not known)
            if (issue.plainText.isNotBlank()) {
                Text(
                    text = issue.plainText,
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(Modifier.height(16.dp))
            }
            // (2) the provider's exact words, byte-exact, never translated
            if (issue.exactWords.isNotEmpty()) {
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
            }
            // (3) provider limitation or refusal, not EvenSteven
            Text(
                text = when {
                    issue.provider.isBlank() -> stringResource(R.string.provider_refusal_attribution_unknown)
                    issue.isLimitation -> stringResource(R.string.provider_issue_limitation, issue.provider)
                    else -> stringResource(R.string.provider_refusal_attribution, issue.provider)
                },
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
                text = if (issue.provider.isBlank()) {
                    stringResource(R.string.provider_issue_portal_line_unknown)
                } else {
                    stringResource(R.string.provider_issue_portal_line, issue.provider)
                },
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
    onDismiss: () -> Unit,
    /** When non-null, this already-final text is shown/copied as-is (no template fill). */
    finalMessage: String? = null
) {
    val context = LocalContext.current
    val message = remember(issue, fill, finalMessage) { finalMessage ?: fillSupportMessage(issue, fill) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.attachwarn_fails_title, issue.provider)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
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
                // Exactly what the button below copies.
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        textDirection = TextDirection.Ltr
                    ),
                    modifier = Modifier.testTag("video_not_carried_support_message")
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
