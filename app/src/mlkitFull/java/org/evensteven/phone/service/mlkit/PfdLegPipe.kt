package org.evensteven.phone.service.mlkit

import android.os.ParcelFileDescriptor
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android [LegPipe] over `ParcelFileDescriptor.createPipe()` (#834,
 * DESIGN-D 4.4).
 *
 * The read end is handed to `AudioSource.fromPfd` (which takes ownership); the
 * write end is ours and only this class closes it, exactly once behind
 * [PfdWriteEnd.closed].
 */
class PfdReadEnd(val pfd: ParcelFileDescriptor) : LegPipeReadEnd

class PfdWriteEnd(private val out: OutputStream) : LegPipeWriteEnd {
    private val closed = AtomicBoolean(false)

    override fun write(bytes: ByteArray): Int = try {
        out.write(bytes)
        bytes.size
    } catch (_: IOException) {
        // Reader gone (closed pipe): the stream owner reopens or terminates.
        -1
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { out.close() }
        }
    }

    override fun isClosed(): Boolean = closed.get()
}

class PfdLegPipe private constructor(
    read: ParcelFileDescriptor,
    write: ParcelFileDescriptor,
) : LegPipe {
    override val readEnd: LegPipeReadEnd = PfdReadEnd(read)
    override val writeEnd: LegPipeWriteEnd =
        PfdWriteEnd(ParcelFileDescriptor.AutoCloseOutputStream(write))

    companion object {
        fun create(): PfdLegPipe {
            val ends = ParcelFileDescriptor.createPipe()
            return PfdLegPipe(ends[0], ends[1])
        }
    }
}

/** Real pipe factory for production builds and instrumented tests. */
object PfdLegPipeFactory : LegPipeFactory {
    override fun create(): LegPipe = PfdLegPipe.create()
}
