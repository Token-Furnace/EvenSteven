package org.evensteven.counterjoin

/**
 * Receiving-side core for the "(n/m)" counter join (counter-join #747).
 *
 * Pure, engine-neutral, JVM-only: no Android or SIP/engine imports.  The functions
 * here are a presentation layer over stored rows; they never mutate a row and never
 * delete anything.  A completed join is therefore reversible: the [JoinedSet] still
 * names every original piece row id, and the piece rows themselves remain stored.
 *
 * Contract (see RULES.md):
 *  - Candidate body: ends with ` ?\((\d{1,2})/(\d{1,2})\)$`, numeric bounds
 *    1 <= n <= m <= 20 and m >= 2.  The match is anchored at the very end of the
 *    body (the optional single U+0020 before the parens is part of the matched
 *    suffix; any other whitespace before the counter is payload).
 *  - [joinPresentation] processes incoming rows in stable ascending `timestampMs`
 *    order (ties keep input order), keyed by (sender, line, m).
 *  - A set completes when pieces 1..m are present exactly once and every
 *    consecutive arrival is within 120000 ms.  It then becomes one [JoinItem.Joined]
 *    at the piece-1 row's position, with byte-identical text = concatenation of
 *    the piece payloads in n order and the piece-1 timestamp.
 *  - Incomplete sets never join; their pieces stay individual, counters visible.
 */

data class JoinRow(
    val id: String,
    val sender: String,
    val line: String,
    val body: String,
    val timestampMs: Long,
    val incoming: Boolean = true,
)

data class Counter(val n: Int, val m: Int)

data class CounterSplit(val counter: Counter, val payload: String)

data class JoinedSet(
    val pieceRowIds: List<String>,
    val text: String,
    val timestampMs: Long,
)

sealed interface JoinItem {
    data class Message(val rowId: String) : JoinItem
    data class Joined(val set: JoinedSet) : JoinItem
}

/**
 * ` ?\((\d{1,2})/(\d{1,2})\)$` with the counter bounds applied.
 *
 * Java/Kotlin `$` can also match before a final line terminator, so the match is
 * additionally required to end exactly at the end of the body.  That keeps a
 * trailing newline/CR after the counter from being mistaken for the counter and
 * keeps the joiner from trimming or normalising anything.
 */
private val COUNTER_END = Regex(" ?\\(([0-9]{1,2})/([0-9]{1,2})\\)$")

private data class ParsedCounter(
    val counter: Counter,
    val suffix: String,
    val payload: String,
)

private fun parseCounter(body: String): ParsedCounter? {
    val match = COUNTER_END.find(body) ?: return null
    // `$` in Java may match before a final line terminator: require the very end.
    if (match.range.last != body.length - 1) return null

    val n = match.groupValues[1].toIntOrNull() ?: return null
    val m = match.groupValues[2].toIntOrNull() ?: return null

    // 1 <= n <= m <= 20 and m >= 2.  Leading zeros are numeric ("(01/02)" == 1/2).
    if (n < 1 || n > 20 || m < 2 || m > 20 || n > m) return null

    val suffix = body.substring(match.range)
    return ParsedCounter(
        counter = Counter(n, m),
        suffix = suffix,
        payload = body.substring(0, match.range.first),
    )
}

/**
 * The counter at the end of [body], or null when [body] is not a candidate.
 *
 * Candidates require 1 <= n <= m <= 20 and m >= 2.  " (1/2)" and " (01/02)"
 * both parse; a body that does not end in a valid counter (including m == 1,
 * n == 0, n > m, m > 20, or a counter not at the very end) returns null.
 */
fun counterOf(body: String): Counter? = parseCounter(body)?.counter

/**
 * The counter and payload of [body], or null when [body] is not a candidate.
 *
 * [CounterSplit.payload] is the body with exactly the matched suffix removed:
 * one space plus the counter when that space is part of the match, otherwise
 * just the counter.  Whitespace before the counter is not trimmed; it stays in
 * the payload.  An empty payload is allowed.
 */
fun splitCounter(body: String): CounterSplit? {
    val parsed = parseCounter(body) ?: return null
    return CounterSplit(counter = parsed.counter, payload = parsed.payload)
}

/**
 * The exact text that would be removed from the end of [body] to obtain a
 * payload: one U+0020 plus the counter when the optional space is present,
 * otherwise the counter alone.  Null when [body] is not a candidate.
 */
fun counterSuffix(body: String): String? = parseCounter(body)?.suffix

private data class SetKey(
    val sender: String,
    val line: String,
    val m: Int,
)

private data class JoinPiece(
    val row: JoinRow,
    val payload: String,
)

private data class OpenSet(
    val pieces: LinkedHashMap<Int, JoinPiece>,
    var lastArrivalMs: Long,
)

/** Maximum allowed gap between consecutive arrivals of one open set. */
private const val JOIN_WINDOW_MS = 120_000L

/**
 * Presentation of [rows] for the counter join.
 *
 * Incoming rows are processed in stable ascending `timestampMs` order (ties keep
 * input order); non-candidate rows and rows with [JoinRow.incoming] == false
 * never open or join a set and stay individual [JoinItem.Message]s.  For each
 * (sender, line, m) key, pieces are accumulated.  A piece 1 arriving while the
 * open set already contains piece 1 closes that set unjoined and starts a new
 * one (duplicate 1 / second set); a piece 1 arriving into an open set that
 * lacks piece 1 is added to that set so an out-of-order 2,1,3 still joins
 * (spec lines 15-16).  A duplicate n > 1 closes the open set unjoined (and the
 * duplicate row stays individual, without seeding a new set), and a gap greater
 * than 120000 ms between consecutive arrivals closes the open set unjoined
 * before the new arrival starts a fresh set.
 *
 * When a set holds exactly pieces 1..m once, it is removed from the open sets
 * and emitted later as one [JoinItem.Joined] placed at the piece-1 row's
 * position, with [JoinedSet.text] equal to the concatenation of the payloads in
 * n order (byte-identical to the original text when the pieces came from the
 * splitter) and [JoinedSet.timestampMs] equal to the piece-1 timestamp.  The
 * other piece rows are replaced by that single item; rows between the pieces
 * keep their relative order around it.  Incomplete sets produce no joined item
 * and leave their pieces untouched.
 */
fun joinPresentation(rows: List<JoinRow>): List<JoinItem> {
    val ordered = rows.sortedWith(compareBy { it.timestampMs })

    val open = LinkedHashMap<SetKey, OpenSet>()
    val completed = mutableListOf<JoinedSet>()

    for (row in ordered) {
        if (!row.incoming) continue

        val parsed = parseCounter(row.body) ?: continue
        val key = SetKey(row.sender, row.line, parsed.counter.m)
        val current = open[key]

        if (current == null) {
            // Seed a new set with this piece (out-of-order first piece is fine).
            open[key] = OpenSet(
                pieces = linkedMapOf(parsed.counter.n to JoinPiece(row, parsed.payload)),
                lastArrivalMs = row.timestampMs,
            )
            continue
        }

        // Expiry first: a stale leftover must not swallow piece n of a new text.
        if (row.timestampMs - current.lastArrivalMs > JOIN_WINDOW_MS) {
            // Window violated between consecutive arrivals: close unjoined,
            // then treat this arrival as a first piece of a new set.
            open[key] = OpenSet(
                pieces = linkedMapOf(parsed.counter.n to JoinPiece(row, parsed.payload)),
                lastArrivalMs = row.timestampMs,
            )
            continue
        }

        if (current.pieces.containsKey(parsed.counter.n)) {
            if (parsed.counter.n == 1) {
                // Piece 1 while the open set already has piece 1: this is a
                // duplicate 1 / a second set starting at piece 1.  Close the
                // open set unjoined and seed a new one with this row.
                //
                // NOTE: RULES line 14 says "arrival 2,1,3 joins", so a piece 1
                // arriving into an open set that does NOT yet contain piece 1 is
                // the missing piece of that same set (out-of-order join per
                // spec line 15/16), not a new set.  Only when piece 1 is already
                // present is the open set closed and replaced.
                open[key] = OpenSet(
                    pieces = linkedMapOf(1 to JoinPiece(row, parsed.payload)),
                    lastArrivalMs = row.timestampMs,
                )
            } else {
                // Duplicate n (n > 1): close the open set unjoined; this row
                // stays an individual bubble and does not seed a new set.
                open.remove(key)
            }
            continue
        }

        current.pieces[parsed.counter.n] = JoinPiece(row, parsed.payload)
        current.lastArrivalMs = row.timestampMs

        val m = parsed.counter.m
        if (current.pieces.size == m && (1..m).all { current.pieces.containsKey(it) }) {
            val ids = ArrayList<String>(m)
            val text = StringBuilder()
            for (n in 1..m) {
                val piece = current.pieces[n]!!
                ids.add(piece.row.id)
                text.append(piece.payload)
            }
            completed.add(
                JoinedSet(
                    pieceRowIds = ids,
                    text = text.toString(),
                    timestampMs = current.pieces.getValue(1).row.timestampMs,
                )
            )
            open.remove(key)
        }
    }

    // Map each completed set by its piece-1 row and collect the other piece rows.
    val joinedByFirstRow = HashMap<String, JoinedSet>(completed.size * 2)
    val otherPieceIds = HashSet<String>()
    for (set in completed) {
        joinedByFirstRow[set.pieceRowIds.first()] = set
        for (id in set.pieceRowIds.drop(1)) otherPieceIds.add(id)
    }

    val result = ArrayList<JoinItem>(ordered.size)
    for (row in ordered) {
        if (row.id in otherPieceIds) continue
        val set = joinedByFirstRow[row.id]
        if (set != null) {
            result.add(
                JoinItem.Joined(
                    JoinedSet(set.pieceRowIds, set.text, set.timestampMs)
                )
            )
        } else {
            result.add(JoinItem.Message(row.id))
        }
    }
    return result
}