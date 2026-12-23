package org.evensteven.phone.report

/**
 * Issue #828: turns a crash or freeze into stack lines that name code and
 * nothing else.
 *
 * Exception messages are never copied: they can hold numbers, SIP addresses,
 * contact names or message text. Class names, method names, file names and line
 * numbers come from the program, not from the user. Every frame is kept, not
 * only org.evensteven ones: a release build renames packages (R8), and the
 * standard "at a.b.c(SourceFile:12)" form is what `retrace` needs.
 */
object StackLines {

    private const val MAX_FRAMES = 30
    private const val MAX_CAUSES = 4

    private val frame =
        Regex("at [\\w$.<>/@-]{1,300}\\((?:Native [Mm]ethod|Unknown Source(?::\\d+)?|[\\w$.-]{1,100}(?::\\d+)?)\\)")

    fun ofThrowable(throwable: Throwable): List<String> {
        val lines = mutableListOf<String>()
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth <= MAX_CAUSES) {
            // The top class is a field of its own in the record.
            if (depth > 0) lines += "Caused by: ${current.javaClass.name}"
            current.stackTrace.take(MAX_FRAMES).forEach { element ->
                "at $element".takeIf { frame.matches(it) }?.let(lines::add)
            }
            current = current.cause
            depth++
        }
        return lines
    }

    /**
     * The main thread's frames from an ANR trace
     * (ApplicationExitInfo.getTraceInputStream, Android 11+). Lock and state
     * lines, native library paths and other threads are left out. Reading stops
     * at the end of the main thread's block.
     */
    fun ofAnrTrace(trace: Sequence<String>): List<String> =
        trace.dropWhile { !it.startsWith("\"main\" ") }
            .drop(1)
            .takeWhile { it.isNotBlank() }
            .map { it.trim() }
            .filter { frame.matches(it) }
            .take(MAX_FRAMES)
            .toList()
}
