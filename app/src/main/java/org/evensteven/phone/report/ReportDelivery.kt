package org.evensteven.phone.report

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.net.URLEncoder

/**
 * Issue #828: hands a reviewed report to an app the user picks. No network
 * request is made here; sending to our own server is [ReportIntake]. EvenSteven
 * cannot know whether the other app really sent the report, so it never claims that.
 */
object ReportDelivery {

    private const val SUBJECT = "EvenSteven problem report"
    private const val NEW_ISSUE = "https://github.com/Token-Furnace/EvenSteven/issues/new"

    /** GitHub refuses addresses of about 8 KB and more. */
    private const val MAX_URL_LENGTH = 7_500

    fun share(context: Context, text: String): Boolean = open(
        context,
        Intent.createChooser(
            Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, SUBJECT)
                .putExtra(Intent.EXTRA_TEXT, text),
            null,
        ),
    )

    /** Opens a filled-in, not yet submitted, public issue in the browser. */
    fun github(context: Context, url: String): Boolean =
        open(context, Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    /** null when the report does not fit; it is never shortened behind the user's back. */
    fun githubUrl(text: String): String? =
        "$NEW_ISSUE?title=${encode("[Bug] ")}&body=${encode(text)}"
            .takeIf { it.length <= MAX_URL_LENGTH }

    /**
     * For a report too long for the address bar: the new-issue page carries only
     * the title and a short "paste here" body; the report itself travels by
     * clipboard, full and unshortened.
     */
    fun githubPasteUrl(pasteBody: String): String =
        "$NEW_ISSUE?title=${encode("[Bug] ")}&body=${encode(pasteBody)}"

    /** True when the clipboard took [text]; a missing clipboard service says so instead. */
    fun copy(context: Context, text: String): Boolean {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText(SUBJECT, text))
        return true
    }

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun open(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}
