package org.evensteven.phone.sms

/**
 * Issue #1509: what the SIM message history load did, for Report a problem.
 * Holds only counts, durations, fixed stage names and exception class names:
 * never a message, number, name, id or exception message.
 */
class MessageLoadDiagnostics(private val clock: () -> Long) {

    enum class Stage { OUTBOX_CLEANUP, SETTLE, SMS_QUERY, MMS_QUERY, MAPPING }

    /** One read of the message store. Fields are written by the loading thread. */
    inner class Run internal constructor(val number: Int, internal val startedAt: Long) {
        @Volatile var stage = Stage.OUTBOX_CLEANUP
        @Volatile var smsRows = 0
        @Volatile var mmsRows = 0
        @Volatile var mmsTotal = 0
        @Volatile internal var threads = 0
        @Volatile internal var tookMs = 0L

        /** A failure the load swallows or passes on. */
        fun failed(error: Throwable) = problem(this, error.javaClass.simpleName)

        /** The provider answered with no cursor at all. */
        fun nullCursor() = problem(this, "null_cursor")

        fun finished(threadCount: Int) = synchronized(this@MessageLoadDiagnostics) {
            threads = threadCount
            tookMs = clock() - startedAt
            running.remove(this)
            finishedCount++
            last = this
        }

        /** The load ended by throwing. */
        fun aborted(error: Throwable) = synchronized(this@MessageLoadDiagnostics) {
            failed(error)
            running.remove(this)
            Unit
        }

        internal fun rows() = "SMS $smsRows, MMS $mmsRows of $mmsTotal"
    }

    private var startedCount = 0
    private var finishedCount = 0
    private var cacheHits = 0
    private var roleClosed = 0
    private var storeChanges = 0
    private val running = mutableListOf<Run>()
    private var last: Run? = null
    private val problems = ArrayDeque<String>()
    private var screen = "not opened"

    @Synchronized
    fun begin(): Run = Run(++startedCount, clock()).also { running += it }

    @Synchronized
    fun cacheHit() { cacheHits++ }

    @Synchronized
    fun roleGateClosed() { roleClosed++ }

    @Synchronized
    fun storeChanged() { storeChanges++ }

    /** What the Messages tab was last given to draw. */
    @Synchronized
    fun onScreen(sim: Int, total: Int, shown: Int, searching: Boolean) {
        screen = "SIM conversations $sim, all $total, shown $shown, search ${if (searching) "on" else "off"}"
    }

    @Synchronized
    private fun problem(run: Run, what: String) {
        problems.addLast("load ${run.number} at ${run.stage.name.lowercase()}: $what")
        if (problems.size > MAX_PROBLEMS) problems.removeFirst()
    }

    @Synchronized
    fun lines(): List<String> = buildList {
        add("Loads: started $startedCount, finished $finishedCount, cache hits $cacheHits, " +
            "no SMS role $roleClosed, store changes $storeChanges")
        running.takeLast(MAX_RUNNING).forEach {
            add("Still loading: load ${it.number}, ${(clock() - it.startedAt) / 1000} s, " +
                "at ${it.stage.name.lowercase()}, ${it.rows()}")
        }
        if (running.size > MAX_RUNNING) add("Still loading in all: ${running.size}")
        last?.let { add("Last finished: load ${it.number}, ${it.tookMs} ms, ${it.rows()}, threads ${it.threads}") }
        problems.forEach { add("Problem: $it") }
        add("Screen: $screen")
    }

    companion object {
        private const val MAX_PROBLEMS = 8
        private const val MAX_RUNNING = 3

        /** This process's record. */
        val shared = MessageLoadDiagnostics { System.nanoTime() / 1_000_000 }
    }
}
