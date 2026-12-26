package org.evensteven.phone.service.npucaption

import java.io.IOException
import java.io.InputStream

/**
 * A streaming bzip2 decoder (#834). Android has no bzip2 decoder and no new
 * library may be added, so the NPU caption pack archives (`.tar.bz2`) are read
 * here: the block CRC of every block and the stream CRC are checked while the
 * bytes stream out, so a corrupt or truncated archive never reaches the model
 * directory, and a truncated stream is reported instead of partial output.
 *
 * Pure JVM/stdlib - no Android imports - so the decoder is unit tested with
 * small embedded archives. One block is held in memory at a time (the format's
 * inverse BWT needs it whole); the archive itself is streamed and never
 * buffered.
 *
 * Throws [Bzip2Exception] (an [IOException]) on any format, CRC or truncation
 * error; the stream CRC is checked before the stream ends.
 */
class Bzip2InputStream(source: InputStream) : InputStream() {

    class Bzip2Exception(message: String) : IOException(message)

    private val br = BitReader(java.io.BufferedInputStream(source, 1 shl 16))
    private var eof = false
    private var fileCrc: Long = 0
    private var blockCrc: Long = 0
    private var wantBlockCrc: Long = 0
    private var blockSize = 0
    private var tt = IntArray(0)
    private var c = IntArray(256)
    private var preRle = IntArray(0)
    private var preRleUsed = 0
    private var tPos = 0
    private var repeats = 0L
    private var lastByte = -1
    private var byteRepeats = 0L

    init {
        setup(true)
    }

    private fun fail(message: String): Nothing = throw Bzip2Exception(message)

    private fun setup(needMagic: Boolean) {
        if (needMagic) {
            if (br.readBits(16) != 0x425aL) fail("bad magic value")
        }
        if (br.readBits(8) != 'h'.code.toLong()) fail("non-Huffman entropy encoding")
        val level = br.readBits(8)
        if (level < '1'.code || level > '9'.code) fail("invalid compression level")
        fileCrc = 0
        blockSize = 100 * 1000 * (level - '0'.code).toInt()
        if (tt.size < blockSize) tt = IntArray(blockSize)
        br.check()
    }

    override fun read(): Int {
        val one = ByteArray(1)
        while (true) {
            val n = read(one, 0, 1)
            if (n == 1) return one[0].toInt() and 0xff
            if (n == 0) continue
            return -1
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (eof) return -1
        if (length == 0) return 0
        while (true) {
            val n = readFromBlock(buffer, offset, length)
            if (n > 0 || length == 0) {
                blockCrc = updateCrc(blockCrc, buffer, offset, n)
                return n
            }
            // End of block: check CRC before trusting anything that follows.
            if (blockCrc != wantBlockCrc) fail("block checksum mismatch")
            nextBlock()
            if (eof) return -1
        }
    }

    private fun nextBlock() {
        val magic = br.readBits64(48)
        when {
            magic == 0x314159265359L -> readBlock()
            magic == 0x177245385090L -> {
                val wantFileCrc = br.readBits64(32).toInt()
                if (fileCrc.toInt() != wantFileCrc) fail("file checksum mismatch")
                val rem = br.bits % 8
                if (rem != 0) br.readBits(rem)
                eof = true
            }
            else -> fail("bad magic value found")
        }
        br.check()
    }

    /** Fills [buffer] with run-length-decoded block bytes; 0 means the block is done. */
    private fun readFromBlock(buffer: ByteArray, offset: Int, length: Int): Int {
        var n = 0
        while ((repeats > 0L || preRleUsed < preRle.size) && n < length) {
            if (repeats > 0L) {
                buffer[offset + n] = lastByte.toByte()
                n++
                repeats--
                if (repeats == 0L) lastByte = -1
                continue
            }
            tPos = preRle[tPos]
            val b = (tPos and 0xff).toByte()
            tPos = tPos ushr 8
            preRleUsed++
            if (byteRepeats == 3L) {
                repeats = b.toLong() and 0xff
                byteRepeats = 0L
                continue
            }
            // Unsigned: a signed 0xff would equal the "no byte yet" marker -1.
            val value = b.toInt() and 0xff
            if (lastByte == value) byteRepeats++ else byteRepeats = 0L
            lastByte = value
            buffer[offset + n] = b
            n++
        }
        return n
    }

    private fun readBlock() {
        wantBlockCrc = br.readBits64(32)
        blockCrc = 0L
        fileCrc = (((fileCrc shl 1) or (fileCrc ushr 31)) xor wantBlockCrc) and 0xffffffffL
        if (br.readBits(1) != 0L) fail("deprecated randomized files")
        val origPtr = br.readBits(24).toInt()

        val symbolRangeUsedBitmap = br.readBits(16).toInt()
        val symbolPresent = BooleanArray(256)
        var numSymbols = 0
        for (symRange in 0 until 16) {
            if (symbolRangeUsedBitmap and (1 shl (15 - symRange)) != 0) {
                val bits = br.readBits(16).toInt()
                for (symbol in 0 until 16) {
                    if (bits and (1 shl (15 - symbol)) != 0) {
                        symbolPresent[16 * symRange + symbol] = true
                        numSymbols++
                    }
                }
            }
        }
        if (numSymbols == 0) fail("no symbols in input")

        val numHuffmanTrees = br.readBits(3).toInt()
        if (numHuffmanTrees < 2 || numHuffmanTrees > 6) fail("invalid number of Huffman trees")
        val numSelectors = br.readBits(15).toInt()
        val treeIndexes = ByteArray(numSelectors)
        val mtfTreeDecoder = MtfRange(numHuffmanTrees)
        for (i in treeIndexes.indices) {
            var count = 0
            while (br.readBits(1) != 0L) {
                count++
                if (count >= numHuffmanTrees) fail("tree index too large")
            }
            treeIndexes[i] = mtfTreeDecoder.decode(count).toByte()
        }
        br.check()

        val symbols = ByteArray(numSymbols)
        var nextSymbol = 0
        for (i in 0 until 256) {
            if (symbolPresent[i]) {
                symbols[nextSymbol] = i.toByte()
                nextSymbol++
            }
        }
        val mtf = MtfList(symbols)
        numSymbols += 2
        val huffmanTrees = arrayOfNulls<HuffmanTree>(numHuffmanTrees)
        val lengths = IntArray(numSymbols)
        for (i in huffmanTrees.indices) {
            var length = br.readBits(5).toInt()
            for (j in lengths.indices) {
                while (true) {
                    if (length < 1 || length > 20) fail("Huffman length out of range")
                    if (br.readBits(1) == 0L) break
                    if (br.readBits(1) != 0L) length-- else length++
                }
                lengths[j] = length
            }
            huffmanTrees[i] = HuffmanTree(lengths)
        }
        br.check()

        if (treeIndexes.isEmpty()) fail("no tree selectors given")
        var selectorIndex = 1
        var current = huffmanTrees[treeIndexes[0].toInt()]!!
        var bufIndex = 0
        var runLen = 0
        var repeatPower = 0
        c.fill(0)
        var decoded = 0
        while (true) {
            if (decoded == 50) {
                if (selectorIndex >= numSelectors) fail("insufficient selector indices for number of symbols")
                current = huffmanTrees[treeIndexes[selectorIndex].toInt()]!!
                selectorIndex++
                decoded = 0
            }
            val v = current.decode(br).toInt()
            decoded++
            if (v < 2) {
                if (runLen == 0) repeatPower = 1
                runLen += repeatPower shl v
                repeatPower = repeatPower shl 1
                if (runLen > 2 * 1024 * 1024) fail("repeat count too large")
                continue
            }
            if (runLen > 0) {
                if (runLen > blockSize - bufIndex) fail("repeats past end of block")
                for (i in 0 until runLen) {
                    val b = mtf.first()
                    tt[bufIndex] = b.toInt() and 0xff
                    c[b.toInt() and 0xff]++
                    bufIndex++
                }
                runLen = 0
            }
            if (v == numSymbols - 1) break
            val b = mtf.decode(v - 1)
            if (bufIndex >= blockSize) fail("data exceeds block size")
            tt[bufIndex] = b.toInt() and 0xff
            c[b.toInt() and 0xff]++
            bufIndex++
        }
        br.check()
        if (origPtr >= bufIndex) fail("origPtr out of bounds")
        preRle = tt.copyOf(bufIndex)
        preRleUsed = 0
        tPos = inverseBwt(preRle, origPtr, c)
        lastByte = -1
        byteRepeats = 0L
        repeats = 0L
    }

    private fun inverseBwt(tt: IntArray, origPtr: Int, c: IntArray): Int {
        var sum = 0
        for (i in 0 until 256) {
            sum += c[i]
            c[i] = sum - c[i]
        }
        for (i in tt.indices) {
            val b = tt[i] and 0xff
            tt[c[b]] = tt[c[b]] or (i shl 8)
            c[b]++
        }
        return tt[origPtr] ushr 8
    }

    private companion object {
        private val crcTab = IntArray(256).also { tab ->
            for (i in tab.indices) {
                var crc = i shl 24
                repeat(8) {
                    crc = if (crc < 0) (crc shl 1) xor 0x04c11db7 else crc shl 1
                }
                tab[i] = crc
            }
        }

        fun updateCrc(value: Long, buffer: ByteArray, offset: Int, length: Int): Long {
            var crc = value xor 0xffffffffL
            for (i in 0 until length) {
                val v = buffer[offset + i].toInt() and 0xff
                val idx = ((crc ushr 24).toInt() xor v) and 0xff
                crc = (crcTab[idx].toLong() xor (crc shl 8)) and 0xffffffffL
            }
            return (crc xor 0xffffffffL) and 0xffffffffL
        }
    }
}
