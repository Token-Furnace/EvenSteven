package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import org.evensteven.phone.R
import org.evensteven.phone.spamlist.PendingReview

/**
 * The reviewed warning for a refresh the size guard kept back (#958 ATTEST22):
 * it shows THIS download's diff, and the confirm is the user's explicit
 * acceptance of exactly this download — nothing installs without it, and a
 * stale warning from another download cannot authorize an install.
 */
@Composable
internal fun ReviewedChangeStep(
    review: PendingReview,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(review.name) },
        text = {
            Column {
                Text(
                    stringResource(
                        R.string.spam_list_review_diff,
                        review.snapshot.size,
                        review.beforeCount,
                    )
                )
                Text(stringResource(R.string.spam_list_review_attest))
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("spam_list_review_accept"),
            ) { Text(stringResource(R.string.spam_list_review_accept)) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("spam_list_review_cancel"),
            ) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}
