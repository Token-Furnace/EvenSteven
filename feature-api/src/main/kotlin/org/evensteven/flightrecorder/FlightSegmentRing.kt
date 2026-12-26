package org.evensteven.flightrecorder

import java.io.File

/**
 * Segment ring on disk (issue #744 slice 1, spec B.3): append-only JSONL
 * segments `fr-<boot>-<firstSeq>.jsonl`, 1 MiB each, caps enforced oldest-first
 * when either cap is passed. Directory and clock are injectable (tests fake
 * both); caps constants live in [FlightCaps].
 */
class FlightSegmentRing(
    val directory: File,
    private val clock: FlightClock,
    private val caps: FlightCaps = FlightCaps.DEFAULT,
) {

    private var currentBoot: Long? = null
    private var currentFile: File? = null
    private val lastTouch: MutableMap<File, Long> = HashMap()

    /** All segment files, oldest first (by boot, then firstSeq). */
    fun segments(): List<File> {
        val files = directory.listFiles() ?: return emptyList()
        return files.filter { isSegmentName(it.name) }
            .sortedWith(compareBy({ bootOf(it) }, { firstSeqOf(it) }))
    }

    /**
     * Appends one line to the current segment, rolling to a new
     * `fr-<boot>-<firstSeq>.jsonl` when the current one is full, then enforces
     * the caps. [firstSeq] is the seq of the first event of a new segment.
     */
    fun append(boot: Long, firstSeq: Long, line: String): File {
        directory.mkdirs()
        var file = currentFile
        if (file == null || currentBoot != boot ||
            file.length() + line.toByteArray(Charsets.UTF_8).size + 1 > FlightCaps.SEGMENT_MAX_BYTES
        ) {
            file = segmentFile(boot, firstSeq)
            currentBoot = boot
            currentFile = file
        }
        file.appendText(line + "\n", Charsets.UTF_8)
        lastTouch[file] = clock.nowMs()
        enforceCaps(currentFile) // the segment just appended to stays open: never delete it
        return file
    }

    /**
     * Deletes oldest segments until both caps hold again (spec B.3). [protected] is the
     * segment file a writer still appends to: it is NEVER deleted or rolled away while
     * open - deleting it would unlink the inode the writer holds and every later record
     * would vanish from the ring (reproduced: age cap expired + flush on a wall-clock
     * jump emptied the directory and the next record was lost). Caps are enforced on
     * the closed segments around it; once the segment rolls on size it is closed and
     * becomes deletable like any other.
     */
    fun enforceCaps(protected: File? = null) {
        enforceTraceCaps()
        while (true) {
            val segs = segments()
            if (segs.isEmpty()) return
            val total = segs.sumOf { it.length() } + traces().sumOf { it.length() }
            val oldest = segs.first()
            val age = clock.nowMs() - (lastTouch[oldest] ?: oldest.lastModified())
            if (total <= caps.maxTotalBytes && age <= caps.maxSegmentAgeMs) return
            if (oldest == protected) return // the open segment is kept whole; see KDoc
            oldest.delete()
            lastTouch.remove(oldest)
            currentFile?.takeIf { it == oldest }?.let { currentFile = null }
        }
    }

    /** Exit traces (`exit-<timestamp>-<pid>.trace`) saved beside the segments, oldest first. */
    fun traces(): List<File> = directory.listFiles().orEmpty()
        .filter { it.name.startsWith("exit-") && it.name.endsWith(".trace") }
        .sortedBy { it.lastModified() }

    /** Traces share the age cap and have their own byte cap, so they can never crowd out the records. */
    private fun enforceTraceCaps() {
        val files = traces().toMutableList()
        while (files.isNotEmpty() && (files.sumOf { it.length() } > FlightCaps.TRACES_MAX_BYTES ||
                clock.nowMs() - files.first().lastModified() > caps.maxSegmentAgeMs)) {
            files.removeAt(0).delete()
        }
    }

    /** Total bytes currently on disk in segments. */
    fun totalBytes(): Long = segments().sumOf { it.length() }

    /** Age in ms of the oldest segment (0 when empty). */
    fun oldestAgeMs(): Long {
        val segs = segments()
        if (segs.isEmpty()) return 0L
        val oldest = segs.first()
        return clock.nowMs() - (lastTouch[oldest] ?: oldest.lastModified())
    }

    /** "Delete recordings": removes every segment file. */
    fun deleteAll() {
        for (f in segments()) {
            f.delete()
            lastTouch.remove(f)
        }
        traces().forEach { it.delete() }
        currentFile = null
        currentBoot = null
    }

    private fun segmentFile(boot: Long, firstSeq: Long): File =
        File(directory, "fr-${boot}-${firstSeq}.jsonl")

    private fun isSegmentName(name: String): Boolean =
        name.startsWith("fr-") && name.endsWith(".jsonl")

    private fun bootOf(file: File): Long {
        val part = file.name.removePrefix("fr-").substringBefore('-')
        return part.toLongOrNull() ?: Long.MAX_VALUE
    }

    private fun firstSeqOf(file: File): Long {
        val rest = file.name.removePrefix("fr-").substringAfter('-', "")
        val seq = rest.removeSuffix(".jsonl")
        return seq.toLongOrNull() ?: Long.MAX_VALUE
    }
}
