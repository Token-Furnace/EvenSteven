package org.evensteven.phone.service.npucaption

import java.io.IOException
import java.io.InputStream

/** Bit-level reader over [source]; MSB-first, mirroring the bzip2 format. */
internal class BitReader(private val input: InputStream) {
    var n: Long = 0
    var bits = 0
    var err: IOException? = null

    fun readBits64(count: Int): Long {
        while (count > bits) {
            val b = input.read()
            if (b < 0) {
                if (err == null) err = IOException("unexpected end of bzip2 stream")
                return 0
            }
            n = (n shl 8) or b.toLong()
            bits += 8
        }
        val value = (n ushr (bits - count)) and ((1L shl count) - 1)
        bits -= count
        return value
    }

    fun readBits(count: Int): Long = readBits64(count)

    fun readBit(): Int {
        if (bits > 0) {
            bits--
            return ((n ushr bits) and 1L).toInt()
        }
        return readBits(1).toInt()
    }

    fun check() {
        err?.let { throw it }
    }
}

/** Move-to-front list over 0..range-1, used for the Huffman tree selectors. */
internal class MtfRange(private val list: ByteArray) {
    constructor(range: Int) : this(ByteArray(range) { i -> i.toByte() })

    fun decode(n: Int): Byte {
        val b = list[n]
        list.copyInto(list, 1, 0, n)
        list[0] = b
        return b
    }
}

/** Move-to-front list over the block's used symbols. */
internal class MtfList(private val list: ByteArray) {
    fun first(): Byte = list[0]

    fun decode(n: Int): Byte {
        val b = list[n]
        list.copyInto(list, 1, 0, n)
        list[0] = b
        return b
    }
}

/** Canonical Huffman tree built from code lengths, navigated bit by bit. */
internal class HuffmanTree(lengths: IntArray) {
    private companion object {
        private const val invalid = -1
    }

    private val left = IntArray(4 * lengths.size + 8)
    private val right = IntArray(4 * lengths.size + 8)
    private val leftValue = IntArray(4 * lengths.size + 8) { -1 }
    private val rightValue = IntArray(4 * lengths.size + 8) { -1 }
    private var nextNode = 0
    private var root = 0

    init {
        build(lengths)
    }

    private fun build(lengths: IntArray) {
        val order = lengths.indices.sortedWith(compareBy({ lengths[it] }, { it }))
        var code = 0L
        var len = 32
        val codes = Array(lengths.size) { Triple(0L, 0, 0) }
        for (i in lengths.size - 1 downTo 0) {
            val sym = order[i]
            if (len > lengths[sym]) len = lengths[sym]
            codes[i] = Triple(code and 0xffffffffL, len, sym)
            code += 1L shl (32 - len)
        }
        codes.sortWith(compareBy({ it.first }))
        root = buildNode(codes, 0)
    }

    private fun buildNode(codes: Array<Triple<Long, Int, Int>>, level: Int): Int {
        val test = 1L shl (31 - level)
        var firstRight = codes.size
        for (i in codes.indices) {
            if (codes[i].first and test != 0L) {
                firstRight = i
                break
            }
        }
        val leftCodes = codes.sliceArray(0 until firstRight)
        val rightCodes = codes.sliceArray(firstRight until codes.size)
        if (leftCodes.isEmpty() || rightCodes.isEmpty()) {
            if (codes.size < 2) throw Bzip2InputStream.Bzip2Exception("empty Huffman tree")
            if (level == 31) throw Bzip2InputStream.Bzip2Exception("equal symbols in Huffman tree")
            return if (leftCodes.isEmpty()) buildNode(rightCodes, level + 1) else buildNode(leftCodes, level + 1)
        }
        val nodeIndex = nextNode++
        if (leftCodes.size == 1) {
            left[nodeIndex] = invalid
            leftValue[nodeIndex] = leftCodes[0].third
        } else {
            left[nodeIndex] = buildNode(leftCodes, level + 1)
        }
        if (rightCodes.size == 1) {
            right[nodeIndex] = invalid
            rightValue[nodeIndex] = rightCodes[0].third
        } else {
            right[nodeIndex] = buildNode(rightCodes, level + 1)
        }
        return nodeIndex
    }

    fun decode(br: BitReader): Int {
        var nodeIndex = root
        while (true) {
            val bit = br.readBit()
            val next = if (bit == 1) left[nodeIndex] else right[nodeIndex]
            if (next == invalid) {
                return if (bit == 1) leftValue[nodeIndex] else rightValue[nodeIndex]
            }
            nodeIndex = next
        }
    }
}
