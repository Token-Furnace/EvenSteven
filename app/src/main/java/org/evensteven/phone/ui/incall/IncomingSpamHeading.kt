package org.evensteven.phone.ui.incall

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.IncomingSpamWarning

@Composable
internal fun IncomingSpamHeading(warning: IncomingSpamWarning) {
    val online = warning is IncomingSpamWarning.Online
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(bottom = 6.dp)
            .testTag(if (online) "incoming_scam_check_warning" else "incoming_spam_warning")
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Rounded.Warning, contentDescription = null,
                tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(22.dp)
            )
            Text(
                text = when (warning) {
                    is IncomingSpamWarning.Listed -> stringResource(R.string.spam_warning, warning.name)
                    is IncomingSpamWarning.Online -> stringResource(R.string.spam_chip_headline)
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.error,
                modifier = if (online) Modifier.testTag("scam_check_headline") else Modifier
            )
        }
        (warning as? IncomingSpamWarning.Online)?.reports?.let { count ->
            Text(
                text = pluralStringResource(R.plurals.spam_chip_reports, count, count),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag("scam_check_reports")
            )
        }
    }
}

@Composable
internal fun ScamCallCheckCredit(page: String?, onOpen: (String) -> Unit) {
    val credit = stringResource(R.string.spam_chip_attribution)
    val open by rememberUpdatedState(onOpen)
    val linkColor = MaterialTheme.colorScheme.primary
    // The annotated text owns TalkBack and taps on the glyphs. Only taps in
    // the rest of the 48 dp target reach the parent. Leave a gap below it.
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.padding(bottom = 8.dp).heightIn(min = 48.dp)
            .testTag("scam_check_attribution")
            .then(if (page == null) Modifier else Modifier.pointerInput(page) {
                detectTapGestures { open(page) }
            })
    ) {
        Text(
            text = buildAnnotatedString {
                if (page == null) {
                    append(credit)
                } else {
                    val style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
                    withLink(LinkAnnotation.Url(page, TextLinkStyles(style)) { open(page) }) {
                        append(credit)
                    }
                }
            },
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
    }
}
