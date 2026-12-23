package org.evensteven.flightrecorder

import java.io.File
import java.io.RandomAccessFile

/**
 * Injectable fsync for the flight recorder (issue #744 slice 1, spec B.3):
 * `sms.rx`, `sms.tx`, `call.*` and `proc` events are flushed and fsynced at
 * once; tests inject a counting fake to prove the policy is honoured.
 */
fun interface FlightFsync {
    fun fsync(file: File)

    companion object {
        /** The real fsync: forces file data to stable storage. */
        val real: FlightFsync = FlightFsync { file ->
            RandomAccessFile(file, "rw").use { raf -> raf.fd.sync() }
        }
    }
}
