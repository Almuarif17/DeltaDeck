package com.deltadeck.manager

import java.io.ByteArrayOutputStream

/**
 * Pure-Kotlin BSDIFF40/BSDIFF42 patch applier (no JNI/NDK).
 *
 * Layout: 32-byte header (magic, then three signed-64 offsets: control
 * length, diff length, new-file length), followed by the control, diff and
 * extra sections. Each section may be raw or bzip2-compressed; a section
 * starting with "BZh[1-9]" is decompressed with the built-in decoder below.
 * Integers are sign-magnitude int64: BSDIFF40 is little-endian and BSDIFF42
 * is big-endian. Every offset and length is bounds-checked and fails closed.
 */
object Bspatch {
    const val MAX_PATCH_BYTES: Int = 32 * 1024 * 1024
    const val MAX_OUTPUT_BYTES: Long = 512L * 1024 * 1024

    private val MAGIC_PREFIX = byteArrayOf(
        'B'.code.toByte(), 'S'.code.toByte(), 'D'.code.toByte(), 'I'.code.toByte(),
        'F'.code.toByte(), 'F'.code.toByte(), '4'.code.toByte(),
    )

    fun apply(old: ByteArray, patch: ByteArray): ByteArray {
        if (patch.size > MAX_PATCH_BYTES) throw IllegalArgumentException("patch exceeds size cap")
        if (patch.size < 32) throw IllegalArgumentException("patch too small")
        for (i in MAGIC_PREFIX.indices) {
            if (patch[i] != MAGIC_PREFIX[i]) throw IllegalArgumentException("bad magic")
        }
        val littleEndian = when (patch[7]) {
            '0'.code.toByte() -> true
            '2'.code.toByte() -> false
            else -> throw IllegalArgumentException("bad magic")
        }
        fun offt(bytes: ByteArray, offset: Int): Long {
            return if (littleEndian) decodeOfftLe(bytes, offset) else decodeOfft(bytes, offset)
        }
        val ctrlLen = offt(patch, 8)
        val diffLen = offt(patch, 16)
        val newLen = offt(patch, 24)
        if (ctrlLen < 0 || diffLen < 0) throw IllegalArgumentException("negative section length")
        if (newLen < 0 || newLen > MAX_OUTPUT_BYTES) {
            throw IllegalArgumentException("output exceeds size cap")
        }
        if (ctrlLen > patch.size.toLong() || diffLen > patch.size.toLong()) {
            throw IllegalArgumentException("truncated patch sections")
        }
        val ctrlStart = 32
        val diffStart = ctrlStart + ctrlLen.toInt()
        val extraStart = diffStart + diffLen.toInt()
        if (extraStart > patch.size) throw IllegalArgumentException("truncated patch sections")

        val ctrl = section(patch.copyOfRange(ctrlStart, diffStart))
        val diff = section(patch.copyOfRange(diffStart, extraStart))
        val extra = section(patch.copyOfRange(extraStart, patch.size))

        val out = ByteArray(newLen.toInt())
        val oldLen = old.size.toLong()
        var oldPos = 0L
        var ctrlPos = 0
        var diffPos = 0
        var extraPos = 0
        var newPos = 0L

        while (newPos < newLen) {
            if (ctrlPos + 24 > ctrl.size) throw IllegalArgumentException("truncated control block")
            val x = offt(ctrl, ctrlPos)
            val y = offt(ctrl, ctrlPos + 8)
            val z = offt(ctrl, ctrlPos + 16)
            ctrlPos += 24
            if (x < 0 || y < 0) throw IllegalArgumentException("negative copy length")
            if (x > newLen - newPos) throw IllegalArgumentException("output overflow")
            if (x > diff.size.toLong() - diffPos) throw IllegalArgumentException("diff block overrun")
            var i = 0L
            while (i < x) {
                val idx = addOldPos(oldPos, i)
                val a: Byte = if (idx >= 0 && idx < oldLen) old[idx.toInt()] else 0
                val b = diff[diffPos + i.toInt()]
                out[(newPos + i).toInt()] = (a + b).toByte()
                i++
            }
            oldPos = addOldPos(oldPos, x)
            diffPos += x.toInt()
            newPos += x
            if (y > extra.size.toLong() - extraPos) {
                throw IllegalArgumentException("extra block overrun")
            }
            if (y > newLen - newPos) throw IllegalArgumentException("output overflow")
            System.arraycopy(extra, extraPos, out, newPos.toInt(), y.toInt())
            extraPos += y.toInt()
            newPos += y
            oldPos = addOldPos(oldPos, z)
        }
        if (newPos != newLen) throw IllegalArgumentException("output length mismatch")
        return out
    }

    private fun section(bytes: ByteArray): ByteArray {
        val isBzip2 = bytes.size >= 4 &&
            bytes[0] == 'B'.code.toByte() &&
            bytes[1] == 'Z'.code.toByte() &&
            bytes[2] == 'h'.code.toByte() &&
            bytes[3] >= '1'.code.toByte() && bytes[3] <= '9'.code.toByte()
        return if (isBzip2) Bunzip2.decompress(bytes, MAX_OUTPUT_BYTES.toInt()) else bytes
    }

    /** Signed-64 big-endian with the sign in the top bit of the first byte (0x80). */
    internal fun decodeOfft(bytes: ByteArray, offset: Int): Long {
        if (offset < 0 || offset + 8 > bytes.size) throw IllegalArgumentException("offt out of bounds")
        var value = (bytes[offset].toInt() and 0x7F).toLong()
        for (i in 1 until 8) {
            value = (value shl 8) or (bytes[offset + i].toLong() and 0xFFL)
        }
        return if (bytes[offset].toInt() and 0x80 != 0) -value else value
    }

    /** Signed-64 little-endian with the sign in the top bit of the last byte (0x80). */
    internal fun decodeOfftLe(bytes: ByteArray, offset: Int): Long {
        if (offset < 0 || offset + 8 > bytes.size) throw IllegalArgumentException("offt out of bounds")
        var value = 0L
        for (i in 7 downTo 0) {
            val b = bytes[offset + i].toInt() and 0xFF
            val masked = if (i == 7) b and 0x7F else b
            value = (value shl 8) or masked.toLong()
        }
        return if (bytes[offset + 7].toInt() and 0x80 != 0) -value else value
    }

    private fun addOldPos(a: Long, b: Long): Long {
        try {
            return Math.addExact(a, b)
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("old position overflow")
        }
    }
}

/** Minimal pure-Kotlin bzip2 stream decompressor with block and stream CRC checks. */
internal object Bunzip2 {
    private const val BLOCK_MAGIC: Long = 0x314159265359L
    private const val STREAM_END_MAGIC: Long = 0x177245385090L

    private val CRC_TABLE = IntArray(256) { i ->
        var c = i shl 24
        repeat(8) {
            c = if ((c ushr 31) != 0) (c shl 1) xor 0x04C11DB7 else c shl 1
        }
        c
    }

    fun decompress(data: ByteArray, maxOutput: Int): ByteArray {
        val br = BitReader(data)
        if (br.readBits(8) != 'B'.code || br.readBits(8) != 'Z'.code ||
            br.readBits(8) != 'h'.code
        ) {
            throw IllegalArgumentException("bad bzip2 header")
        }
        val digit = br.readBits(8)
        if (digit < '1'.code || digit > '9'.code) {
            throw IllegalArgumentException("bad bzip2 block size")
        }
        val maxBlock = 900_000 * (digit - '0'.code) + 1024

        val out = ByteArrayOutputStream()
        var combinedCrc = 0
        var blockCount = 0

        while (true) {
            val magic = (br.readBits(24).toLong() shl 24) or br.readBits(24).toLong()
            if (magic == STREAM_END_MAGIC) {
                val streamCrc = br.readBits(32)
                if (streamCrc != combinedCrc) throw IllegalArgumentException("bzip2 stream CRC mismatch")
                break
            }
            if (magic != BLOCK_MAGIC) throw IllegalArgumentException("bad bzip2 block magic")
            val blockCrc = br.readBits(32)
            if (br.readBit() != 0) throw IllegalArgumentException("randomised bzip2 blocks unsupported")
            val origPtr = br.readBits(24)

            val inUse = BooleanArray(256)
            val used16 = BooleanArray(16)
            for (i in 0 until 16) used16[i] = br.readBit() == 1
            for (i in 0 until 16) {
                if (used16[i]) {
                    for (j in 0 until 16) {
                        if (br.readBit() == 1) inUse[i * 16 + j] = true
                    }
                }
            }
            var nInUse = 0
            for (b in 0 until 256) if (inUse[b]) nInUse++
            if (nInUse == 0) throw IllegalArgumentException("empty bzip2 alphabet")
            val inUseList = IntArray(nInUse)
            var p = 0
            for (b in 0 until 256) if (inUse[b]) inUseList[p++] = b

            val alphaSize = nInUse + 2
            val eob = nInUse + 1
            val nGroups = br.readBits(3)
            if (nGroups < 1 || nGroups > 6) throw IllegalArgumentException("bad bzip2 group count")
            val nSelectors = br.readBits(15)
            if (nSelectors <= 0) throw IllegalArgumentException("bad bzip2 selector count")
            val selectors = IntArray(nSelectors)
            val mtfSel = IntArray(nGroups) { it }
            for (i in 0 until nSelectors) {
                var count = 0
                while (br.readBit() == 1) {
                    count++
                    if (count >= nGroups) throw IllegalArgumentException("bzip2 selector out of range")
                }
                val sel = mtfSel[count]
                System.arraycopy(mtfSel, 0, mtfSel, 1, count)
                mtfSel[0] = sel
                selectors[i] = sel
            }

            val tables = Array(nGroups) {
                val lengths = IntArray(alphaSize)
                var curr = br.readBits(5)
                for (s in 0 until alphaSize) {
                    while (true) {
                        if (br.readBit() == 0) break
                        curr += if (br.readBit() == 0) 1 else -1
                        if (curr < 1 || curr > 20) {
                            throw IllegalArgumentException("bad huffman code length")
                        }
                    }
                    lengths[s] = curr
                }
                HuffTable(lengths)
            }

            var ll = IntArray(8192)
            var llSize = 0
            val counts = IntArray(256)
            fun emitLl(b: Int) {
                if (llSize >= ll.size) ll = ll.copyOf(ll.size * 2)
                ll[llSize++] = b
                counts[b]++
                if (llSize > maxBlock) throw IllegalArgumentException("bzip2 block too large")
            }

            val mtf = inUseList.copyOf()
            var groupPos = 0
            var groupIdx = -1
            var table: HuffTable? = null
            fun nextSymbol(): Int {
                if (groupPos == 0) {
                    groupIdx++
                    if (groupIdx >= nSelectors) throw IllegalArgumentException("bzip2 selector overrun")
                    table = tables[selectors[groupIdx]]
                    groupPos = 50
                }
                groupPos--
                return table!!.decode(br)
            }

            var symbol = nextSymbol()
            while (symbol != eob) {
                if (symbol == 0 || symbol == 1) {
                    var runLen = 0
                    var mult = 1
                    while (symbol == 0 || symbol == 1) {
                        runLen += if (symbol == 0) mult else 2 * mult
                        mult *= 2
                        if (mult < 0 || runLen < 0) throw IllegalArgumentException("bzip2 run too long")
                        symbol = nextSymbol()
                    }
                    var r = 0
                    while (r < runLen) {
                        emitLl(mtf[0])
                        r++
                    }
                } else {
                    val idx = symbol - 1
                    if (idx < 0 || idx >= nInUse) {
                        throw IllegalArgumentException("bzip2 MTF index out of range")
                    }
                    val b = mtf[idx]
                    System.arraycopy(mtf, 0, mtf, 1, idx)
                    mtf[0] = b
                    emitLl(b)
                    symbol = nextSymbol()
                }
            }

            val nblock = llSize
            if (nblock == 0) throw IllegalArgumentException("empty bzip2 block")
            if (origPtr < 0 || origPtr >= nblock) {
                throw IllegalArgumentException("bzip2 origPtr out of range")
            }

            val cum = IntArray(256)
            var sum = 0
            for (b in 0 until 256) {
                cum[b] = sum
                sum += counts[b]
            }
            val nextPos = IntArray(nblock)
            for (i in 0 until nblock) {
                val b = ll[i]
                nextPos[cum[b]] = i
                cum[b]++
            }

            var crc = -1
            var prev = -1
            var runCount = 0
            var pendingCount = false
            var idx = nextPos[origPtr]

            fun emitFinal(b: Int) {
                out.write(b)
                crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor b) and 0xFF]
                if (out.size() > maxOutput) throw IllegalArgumentException("bzip2 output exceeds cap")
            }

            repeat(nblock) {
                val c = ll[idx]
                idx = nextPos[idx]
                if (pendingCount) {
                    var k = 0
                    while (k < c) {
                        emitFinal(prev)
                        k++
                    }
                    pendingCount = false
                    prev = -1
                    runCount = 0
                } else {
                    emitFinal(c)
                    if (c == prev) runCount++ else {
                        prev = c
                        runCount = 1
                    }
                    if (runCount == 4) {
                        pendingCount = true
                        runCount = 0
                    }
                }
            }

            if ((crc xor -1) != blockCrc) throw IllegalArgumentException("bzip2 block CRC mismatch")
            combinedCrc = ((combinedCrc shl 1) or (combinedCrc ushr 31)) xor blockCrc
            blockCount++
            if (blockCount > 100_000) throw IllegalArgumentException("too many bzip2 blocks")
        }
        return out.toByteArray()
    }
}

private class HuffTable(lengths: IntArray) {
    private val maxLen: Int = lengths.max()
    private val firstCode = IntArray(21)
    private val count = IntArray(21)
    private val offset = IntArray(21)
    private val symbols: IntArray

    init {
        for (l in lengths) {
            if (l < 1 || l > 20) throw IllegalArgumentException("bad huffman code length")
            count[l]++
        }
        var code = 0
        var off = 0
        for (len in 1..20) {
            firstCode[len] = code
            offset[len] = off
            code = (code + count[len]) shl 1
            off += count[len]
        }
        val syms = IntArray(lengths.size)
        val fill = offset.copyOf()
        for (s in lengths.indices) {
            val l = lengths[s]
            syms[fill[l]++] = s
        }
        symbols = syms
    }

    fun decode(br: BitReader): Int {
        var code = 0
        for (len in 1..maxLen) {
            code = (code shl 1) or br.readBit()
            val idx = code - firstCode[len]
            if (idx >= 0 && idx < count[len]) return symbols[offset[len] + idx]
        }
        throw IllegalArgumentException("invalid huffman code")
    }
}

private class BitReader(private val data: ByteArray) {
    private var bytePos = 0
    private var bitPos = 0

    fun readBit(): Int {
        if (bytePos >= data.size) throw IllegalArgumentException("unexpected end of bzip2 stream")
        val bit = (data[bytePos].toInt() ushr (7 - bitPos)) and 1
        bitPos++
        if (bitPos == 8) {
            bitPos = 0
            bytePos++
        }
        return bit
    }

    fun readBits(n: Int): Int {
        var v = 0
        repeat(n) { v = (v shl 1) or readBit() }
        return v
    }
}
