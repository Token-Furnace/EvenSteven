package org.evensteven.phone.report

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.evensteven.phone.sip.CallQualitySummary

/** What the user typed. */
data class ReportInput(val description: String, val steps: String, val expected: String)

/** The build and phone the report is written on. */
data class ReportEnvironment(val build: String, val androidApi: Int, val phoneModel: String)

/** [text] is shown to the user and is, character for character, what is sent. */
data class ReportText(val text: String, val removedPrivateDetails: Boolean) {

    companion object {
        /**
         * Headings follow .github/ISSUE_TEMPLATE/bug_report.md. They stay in
         * English because the report is for the maintainers.
         */
        fun build(
            input: ReportInput,
            environment: ReportEnvironment,
            crash: CrashRecord?,
            stoppedCalls: List<StoppedCall>? = null,
            messages: String? = null,
            heldTextDetails: String? = null,
        ): ReportText {
            var removed = false
            val text = buildString {
                listOf(
                    "Description" to input.description,
                    "Steps to Reproduce" to input.steps,
                    "Expected Behavior" to input.expected,
                ).forEach { (heading, typed) ->
                    val clean = ReportSanitizer.sanitizeFreeText(typed)
                    removed = removed || clean.warned
                    if (clean.text.isNotBlank()) append("### $heading\n${clean.text}\n\n")
                }
                appendEnvironment(environment)
                if (!heldTextDetails.isNullOrBlank()) append("\n### Message not saved\n$heldTextDetails\n")
                if (!messages.isNullOrBlank()) append("\n### Messages\n$messages\n")
                if (crash != null) appendCrash(crash)
                if (!stoppedCalls.isNullOrEmpty()) {
                    removed = appendStoppedCalls(stoppedCalls) || removed
                }
            }
            return ReportText(text.trim(), removed)
        }

        /** Everything in it is a figure or a fixed word, so there is nothing to remove. */
        fun callQuality(quality: CallQualitySummary, environment: ReportEnvironment): String = buildString {
            append("### Call quality\n${quality.report()}\n\n")
            appendEnvironment(environment)
        }.trim()

        private fun StringBuilder.appendEnvironment(environment: ReportEnvironment) {
            append("### Environment\n")
            append("EvenSteven: ${environment.build}\n")
            append("Android API: ${environment.androidApi}\n")
            append("Phone: ${environment.phoneModel}\n")
        }

        /** #851 Telemetry 2: stopped calls ride along, number masked last-3 like every export. */
        private fun StringBuilder.appendStoppedCalls(stoppedCalls: List<StoppedCall>): Boolean {
            append("\n### Calls stopped during a call\n")
            var removed = false
            stoppedCalls.forEach { call ->
                val reason = ReportSanitizer.sanitizeFreeText(call.reason)
                val number = ReportSanitizer.sanitizeNumber(call.number)
                removed = removed || reason.warned || number.removed
                append("Call ${number.text} stopped during call (${reason.text})\n")
            }
            append("\n")
            return removed
        }

        private fun StringBuilder.appendCrash(crash: CrashRecord) {
            append("\n### Last crash or freeze\n")
            append("Time: ${utcMinute(crash.timestampMs)}\n")
            append("Build: ${crash.buildVersion} (${crash.buildCode}), Android API ${crash.apiLevel}\n")
            append("```\n")
            append("${crash.errorClassPackage}.${crash.errorClassSimpleName}\n".removePrefix("."))
            crash.frames.forEach { append("$it\n") }
            append("```\n")
        }

        private fun utcMinute(ms: Long): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(Date(ms))
    }
}
