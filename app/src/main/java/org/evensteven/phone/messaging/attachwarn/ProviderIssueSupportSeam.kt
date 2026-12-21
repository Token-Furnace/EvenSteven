package org.evensteven.phone.messaging.attachwarn

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import org.evensteven.phone.R

/**
 * PROVIDER-REJECT slice D: the popup's "Contact <provider> support" action reuses slice B's
 * copy-support-message component through this seam (#757 CORRECTION). Slice B ships the real
 * component in its PR; until it merges the placeholder shows the ready support message in a
 * box with Copy to clipboard (same contract: the user sees it before copying, app opens
 * nothing outside itself).
 */
interface ProviderIssueSupportSeam {
    fun showSupportCopy(context: Context, title: String, message: String)
}

object AttachWarnSupportSeam {
    var impl: ProviderIssueSupportSeam = PlaceholderSupportSeam()
}

class PlaceholderSupportSeam : ProviderIssueSupportSeam {
    override fun showSupportCopy(context: Context, title: String, message: String) {
        val dialog = android.app.AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(message)
            .setNeutralButton(R.string.attachwarn_copy_support) { _, _ ->
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.attachwarn_clipboard_label), message))
                Toast.makeText(context, R.string.attachwarn_support_copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.attachwarn_close, null)
            .show()
    }
}
