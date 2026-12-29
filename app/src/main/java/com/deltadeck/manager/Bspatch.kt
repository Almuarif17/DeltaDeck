package com.deltadeck.manager

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

private const val IO_BUFFER_SIZE = 64 * 1024

/**
 * Pure-Kotlin BSDIFF40/BSDIFF42 patch applier (no JNI/NDK).
 *
 * Layout: 32-byte header (magic, then three signed-64 offsets: control
 * length, diff length, new-file length), followed by the control, diff and
 * extra sections. Each section may be raw or bzip2-compressed; a section
 * starting with "BZh[1-9]" is decompressed with the built-in decoder below.
 * Integers are sign-magnitude int64: BSDIFF40 is little-endian and BSDIFF42
 * is big-endian. Every offset and length is bounds-checked and fails closed.
 * APKs, patches, sections, and output are streamed through files with bounded
 * buffers rather than being retained as whole-file arrays.
 */
object Bspatch {
    const val MAX_PATCH_BYTES: Int = 32 * 1024 * 1024
    const val MAX_OUTPUT_BYTES: Long = 512L * 1024 * 1024

    private val MAGIC_PREFIX = byteArrayOf(
        'B'.code.toByte(), 'S'.code.toByte(), 'D'.code.toByte(), 'I'.code.toByte(),
        'F'.code.toByte(), 'F'.code.toByte(), '4'.code.toByte(),
    )

    /** Applies [patchFile] to [oldFile], writing the rebuilt APK to [outFile]. */
    fun apply(oldFile: File, patchFile: File, outFile: File) {
        val patchLength = patchFile.length()
        if (patchLength > MAX_PATCH_BYTES.toLong()) {
            throw IllegalArgumentException("patch exceeds size cap")
        }
        if (patchLength < 32L) throw IllegalArgumentException("patch too small")

        val header = ByteArray(32)
        FileInputStream(patchFile).use { input ->
            readExactly(input, header, header.size)
        }
        for (i in MAGIC_PREFIX.indices) {
            if (header[i] != MAGIC_PREFIX[i]) throw IllegalArgumentException("bad magic")
        }
        val littleEndian = when (header[7]) {
            '0'.code.toByte() -> true
            '2'.code.toByte() -> false
            else -> throw IllegalArgumentException("bad magic")
        }
        fun offt(bytes: ByteArray, offset: Int): Long {
            return if (littleEndian) decodeOfftLe(bytes, offset) else decodeOfft(bytes, offset)
        }
        val ctrlLen = offt(header, 8)
        val diffLen = offt(header, 16)
        val newLen = offt(header, 24)
        if (ctrlLen < 0 || diffLen < 0) throw IllegalArgumentException("negative section length")
        if (newLen < 0 || newLen > MAX_OUTPUT_BYTES) {
            throw IllegalArgumentException("output exceeds size cap")
        }

        val available = patchLength - 32L
        if (ctrlLen > available || diffLen > available - ctrlLen) {
            throw IllegalArgumentException("truncated patch sections")
        }
        val diffStart = 32L + ctrlLen
        val extraStart = diffStart + diffLen

        var ctrlTemp: File? = null
        var diffTemp: File? = null
        var extraTemp: File? = null
        var outputStarted = false
        var outputComplete = false
        try {
            val parent = outFile.absoluteFile.parentFile
                ?: throw IllegalArgumentException("output parent missing")
            val ctrl = File.createTempFile("bsdiff-ctrl-", ".tmp", parent)
            ctrlTemp = ctrl
            val diff = File.createTempFile("bsdiff-diff-", ".tmp", parent)
            diffTemp = diff
            val extra = File.createTempFile("bsdiff-extra-", ".tmp", parent)
            extraTemp = extra

            materializeSection(patchFile, 32L, ctrlLen, ctrl)
            materializeSection(patchFile, diffStart, diffLen, diff)
            materializeSection(patchFile, extraStart, patchLength - extraStart, extra)

            outputStarted = true
            val written = BufferedOutputStream(FileOutputStream(outFile)).use { output ->
                applySections(
                    oldFile = oldFile,
                    ctrlFile = ctrl,
                    diffFile = diff,
                    extraFile = extra,
                    output = output,
                    newLen = newLen,
                    littleEndian = littleEndian,
                )
            }
            if (written != newLen) throw IllegalArgumentException("output length mismatch")
            outputComplete = true
        } finally {
            ctrlTemp?.delete()
            diffTemp?.delete()
            extraTemp?.delete()
            if (outputStarted && !outputComplete) outFile.delete()
        }
    }

    /** Copies or decompresses one patch-file range into a temporary section file. */
    private fun materializeSection(patchFile: File, start: Long, length: Long, dest: File) {
        FileInputStream(patchFile).use { fileInput ->
            fileInput.channel.position(start)
            val bounded = BoundedInputStream(fileInput, length)
            BufferedInputStream(bounded, IO_BUFFER_SIZE).use { input ->
                input.mark(4)
                val header = ByteArray(4)
                val count = readUpTo(input, header, header.size)
                input.reset()
                val isBzip2 = count == 4 &&
                    header[0] == 'B'.code.toByte() &&
                    header[1] == 'Z'.code.toByte() &&
                    header[2] == 'h'.code.toByte() &&
                    header[3] >= '1'.code.toByte() && header[3] <= '9'.code.toByte()

                BufferedOutputStream(FileOutputStream(dest)).use { output ->
                    if (isBzip2) {
                        Bunzip2.decompress(input, output, MAX_OUTPUT_BYTES)
                    } else {
                        copyExactly(input, output, length)
                    }
                }
            }
        }
    }

    /** Streams control, diff, and extra segments without whole-file arrays. */
    private fun applySections(
        oldFile: File,
        ctrlFile: File,
        diffFile: File,
        extraFile: File,
        output: OutputStream,
        newLen: Long,
        littleEndian: Boolean,
    ): Long {
        val oldLength = oldFile.length()
        val diffLength = diffFile.length()
        val extraLength = extraFile.length()
        val control = ByteArray(24)
        val diffBuffer = ByteArray(IO_BUFFER_SIZE)
        val oldBuffer = ByteArray(IO_BUFFER_SIZE)
        var oldPos = 0L
        var diffPos = 0L
        var extraPos = 0L
        var written = 0L

        fun offt(bytes: ByteArray, offset: Int): Long {
            return if (littleEndian) decodeOfftLe(bytes, offset) else decodeOfft(bytes, offset)
        }

        fun checkOutput(amount: Long) {
            if (amount < 0 || amount > MAX_OUTPUT_BYTES - written) {
                throw IllegalArgumentException("output exceeds size cap")
            }
        }

        return RandomAccessFile(oldFile, "r").use { old ->
            BufferedInputStream(FileInputStream(ctrlFile), IO_BUFFER_SIZE).use { ctrl ->
                BufferedInputStream(FileInputStream(diffFile), IO_BUFFER_SIZE).use { diff ->
                    BufferedInputStream(FileInputStream(extraFile), IO_BUFFER_SIZE).use { extra ->
                        while (written < newLen) {
                            readExactly(ctrl, control, control.size)
                            val x = offt(control, 0)
                            val y = offt(control, 8)
                            val z = offt(control, 16)
                            if (x < 0 || y < 0) throw IllegalArgumentException("negative copy length")
                            if (x > newLen - written) throw IllegalArgumentException("output overflow")
                            if (x > diffLength - diffPos) {
                                throw IllegalArgumentException("diff block overrun")
                            }

                            var i = 0L
                            while (i < x) {
                                val chunkLength = minOf(IO_BUFFER_SIZE.toLong(), x - i).toInt()
                                readExactly(diff, diffBuffer, chunkLength)
                                var chunkOffset = 0
                                while (chunkOffset < chunkLength) {
                                    val oldIndex = addOldPos(oldPos, i + chunkOffset)
                                    val remainingInChunk = chunkLength - chunkOffset
                                    val runLength: Int
                                    if (oldIndex < 0) {
                                        // Bytes before the old APK are zero; raw diff bytes are unchanged.
                                        runLength = if (oldIndex <= -remainingInChunk.toLong()) {
                                            remainingInChunk
                                        } else {
                                            (-oldIndex).toInt()
                                        }
                                        checkOutput(runLength.toLong())
                                        output.write(diffBuffer, chunkOffset, runLength)
                                        written += runLength.toLong()
                                        chunkOffset += runLength
                                    } else if (oldIndex >= oldLength) {
                                        // Bytes past the old APK are zero as well.
                                        runLength = remainingInChunk
                                        checkOutput(runLength.toLong())
                                        output.write(diffBuffer, chunkOffset, runLength)
                                        written += runLength.toLong()
                                        chunkOffset += runLength
                                    } else {
                                        val available = oldLength - oldIndex
                                        runLength = minOf(
                                            minOf(remainingInChunk.toLong(), available),
                                            IO_BUFFER_SIZE.toLong(),
                                        ).toInt()
                                        old.seek(oldIndex)
                                        old.readFully(oldBuffer, 0, runLength)
                                        for (j in 0 until runLength) {
                                            val sum = oldBuffer[j].toInt() + diffBuffer[chunkOffset + j].toInt()
                                            oldBuffer[j] = (sum and 0xFF).toByte()
                                        }
                                        checkOutput(runLength.toLong())
                                        output.write(oldBuffer, 0, runLength)
                                        written += runLength.toLong()
                                        chunkOffset += runLength
                                    }
                                }
                                i += chunkLength.toLong()
                            }
                            oldPos = addOldPos(oldPos, x)
                            diffPos += x

                            if (y > extraLength - extraPos) {
                                throw IllegalArgumentException("extra block overrun")
                            }
                            if (y > newLen - written) throw IllegalArgumentException("output overflow")
                            var remainingY = y
                            while (remainingY > 0) {
                                val chunkLength = minOf(IO_BUFFER_SIZE.toLong(), remainingY).toInt()
                                readExactly(extra, diffBuffer, chunkLength)
                                checkOutput(chunkLength.toLong())
                                output.write(diffBuffer, 0, chunkLength)
                                written += chunkLength.toLong()
                                extraPos += chunkLength.toLong()
                                remainingY -= chunkLength.toLong()
                            }
                            oldPos = addOldPos(oldPos, z)
                        }
                        written
                    }
                }
            }
        }
    }

    private fun copyExactly(input: InputStream, output: OutputStream, length: Long) {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        var remaining = length
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw IllegalArgumentException("truncated patch section")
            if (count == 0) continue
            output.write(buffer, 0, count)
            remaining -= count.toLong()
        }
    }

    private fun readExactly(input: InputStream, buffer: ByteArray, length: Int) {
        var position = 0
        while (position < length) {
            val count = input.read(buffer, position, length - position)
            if (count < 0) throw IllegalArgumentException("unexpected end of patch stream")
            if (count == 0) continue
            position += count
        }
    }

    private fun readUpTo(input: InputStream, buffer: ByteArray, length: Int): Int {
        var position = 0
        while (position < length) {
            val count = input.read(buffer, position, length - position)
            if (count < 0) break
            if (count == 0) continue
            position += count
        }
        return position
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

/** A bounded view of one patch-file section; it never reads beyond that section. */
private class BoundedInputStream(
    private val delegate: InputStream,
    private var remaining: Long,
) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        val value = delegate.read()
        if (value >= 0) remaining--
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0) return -1
        val count = delegate.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (count > 0) remaining -= count.toLong()
        return count
    }

    override fun close() = delegate.close()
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

    /** Decompresses from [input] to [out], enforcing the output cap while writing. */
    fun decompress(input: InputStream, out: OutputStream, maxOutput: Long) {
        val br = BitReader(input)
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

        var written = 0L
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
                if (written >= maxOutput) throw IllegalArgumentException("bzip2 output exceeds cap")
                out.write(b)
                written++
                crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor b) and 0xFF]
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

/** Bounded buffered bit reader over an InputStream. */
private class BitReader(private val input: InputStream) {
    private val buffer = ByteArray(IO_BUFFER_SIZE)
    private var bytePos = 0
    private var bitPos = 0
    private var limit = 0

    private fun fill() {
        while (true) {
            limit = input.read(buffer)
            if (limit < 0) throw IllegalArgumentException("unexpected end of bzip2 stream")
            if (limit > 0) {
                bytePos = 0
                return
            }
        }
    }

    fun readBit(): Int {
        if (bytePos >= limit) fill()
        val bit = (buffer[bytePos].toInt() ushr (7 - bitPos)) and 1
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
