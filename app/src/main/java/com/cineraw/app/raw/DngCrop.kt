package com.cineraw.app.raw

import com.cineraw.app.camera.AspectRatios
import java.io.File
import java.io.RandomAccessFile

/**
 * Writes the DNG default crop (DefaultCropOrigin 50719 and DefaultCropSize 50720) into
 * the raw IFD of a finished DNG file. Lightroom, Darktable and RawTherapee then open the
 * image at the chosen aspect ratio. The raw sensor data is not changed, so the crop can
 * be undone in the editor.
 *
 * TIFF offsets are absolute, so the patch appends a new copy of the raw IFD at the end of
 * the file and points the parent (the header, or a SubIFDs entry) at it. The old entries
 * and data stay where they were.
 */
object DngCrop {

    private const val TAG_SUBIFDS = 330
    private const val TAG_IMAGE_WIDTH = 256
    private const val TAG_IMAGE_LENGTH = 257
    private const val TAG_CFA_PATTERN = 33422
    private const val TAG_ACTIVE_AREA = 50829
    private const val TAG_DEFAULT_CROP_ORIGIN = 50719
    private const val TAG_DEFAULT_CROP_SIZE = 50720
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4
    private const val TYPE_IFD = 13

    /**
     * Adds the crop to [file] in place. [pixelRatio] is width / height in sensor pixels
     * (already turned for a quarter-turn orientation). Returns false if the file is not a
     * readable TIFF/DNG or has no raw IFD. The file is left unchanged in that case.
     */
    fun applyCrop(file: File, pixelRatio: Float): Boolean {
        if (pixelRatio <= 0f || !file.isFile) return false
        return try {
            RandomAccessFile(file, "rw").use { raf -> patch(raf, pixelRatio) }
        } catch (e: Exception) {
            false
        }
    }

    /** One 12-byte IFD entry and the file position it was read from. */
    private class Entry(val pos: Long, val raw: ByteArray, val le: Boolean) {
        val tag: Int get() = raw.readU16(0, le)
        val type: Int get() = raw.readU16(2, le)
        val count: Long get() = raw.readU32(4, le)
    }

    private fun patch(raf: RandomAccessFile, pixelRatio: Float): Boolean {
        val header = ByteArray(8)
        raf.seek(0)
        raf.readFully(header)
        val le = when {
            header[0] == 0x49.toByte() && header[1] == 0x49.toByte() -> true
            header[0] == 0x4D.toByte() && header[1] == 0x4D.toByte() -> false
            else -> return false
        }
        val io = TiffIo(raf, le)
        if (header.readU16(2, le) != 42) return false

        val ifd0 = header.readU32(4, le)
        val (entries0, _) = readIfd(io, ifd0)

        // Find the raw IFD: the one that carries CFAPattern. Usually IFD0, sometimes a SubIFD.
        var rawIfd = -1L
        var pointerPos = -1L
        if (entries0.any { it.tag == TAG_CFA_PATTERN }) {
            rawIfd = ifd0
            pointerPos = 4L
        } else {
            val subs = entries0.firstOrNull { it.tag == TAG_SUBIFDS }
            if (subs != null) {
                val count = subs.count.toInt()
                val valuesAt = if (count * 4 <= 4) subs.pos + 8 else io.u32(subs.pos + 8)
                for (i in 0 until count) {
                    val p = valuesAt + 4L * i
                    val off = io.u32(p)
                    if (readIfd(io, off).first.any { it.tag == TAG_CFA_PATTERN }) {
                        rawIfd = off
                        pointerPos = p
                        break
                    }
                }
            }
        }
        if (rawIfd < 0 || pointerPos < 0) return false

        val (entries, nextIfd) = readIfd(io, rawIfd)

        // Active area (top, left, bottom, right). Fall back to the full image size.
        val active = entries.firstOrNull { it.tag == TAG_ACTIVE_AREA }
            ?.let { longsOf(io, it) }
            ?.takeIf { it.size >= 4 }
        val top: Long
        val left: Long
        val bottom: Long
        val right: Long
        if (active != null) {
            top = active[0]; left = active[1]; bottom = active[2]; right = active[3]
        } else {
            val w = entries.firstOrNull { it.tag == TAG_IMAGE_WIDTH }
                ?.let { longsOf(io, it) }?.firstOrNull() ?: return false
            val h = entries.firstOrNull { it.tag == TAG_IMAGE_LENGTH }
                ?.let { longsOf(io, it) }?.firstOrNull() ?: return false
            top = 0L; left = 0L; bottom = h; right = w
        }
        val areaW = (right - left).toInt()
        val areaH = (bottom - top).toInt()
        if (areaW <= 0 || areaH <= 0) return false

        val (cropW, cropH) = AspectRatios.fit(areaW, areaH, pixelRatio)
        if (cropW <= 0 || cropH <= 0) return false
        // Nothing to crop: the chosen ratio is the active area itself.
        if (cropW >= areaW && cropH >= areaH) return true
        // Keep the origin even so the Bayer pattern stays aligned.
        val originX = ((areaW - cropW) / 2) and 1.inv()
        val originY = ((areaH - cropH) / 2) and 1.inv()

        // Rebuild the raw IFD at the end of the file with the two crop tags added.
        val kept = entries.filter { it.tag != TAG_DEFAULT_CROP_ORIGIN && it.tag != TAG_DEFAULT_CROP_SIZE }
        val total = kept.size + 2
        val ifdStart = align2(raf.length())
        val blockHead = 2 + 12 * total + 4          // count, entries, next-IFD pointer
        val dataStart = ifdStart + blockHead         // 16 bytes of crop values follow
        val newEntries = listOf(
            newEntry(TAG_DEFAULT_CROP_ORIGIN, dataStart, le),
            newEntry(TAG_DEFAULT_CROP_SIZE, dataStart + 8, le),
        )
        val sorted = (kept.map { it.raw } + newEntries).sortedBy { it.readU16(0, le) }

        val block = ByteArray(blockHead + 16)
        block.writeU16(0, total, le)
        sorted.forEachIndexed { i, raw -> raw.copyInto(block, 2 + 12 * i) }
        block.writeU32(2 + 12 * total, nextIfd, le)
        block.writeU32(blockHead, originX.toLong(), le)
        block.writeU32(blockHead + 4, originY.toLong(), le)
        block.writeU32(blockHead + 8, cropW.toLong(), le)
        block.writeU32(blockHead + 12, cropH.toLong(), le)

        if (raf.length() % 2 != 0L) {
            raf.seek(raf.length())
            raf.write(0)
        }
        raf.seek(ifdStart)
        raf.write(block)

        // Point the parent at the new IFD copy.
        val ptr = ByteArray(4)
        ptr.writeU32(0, ifdStart, le)
        raf.seek(pointerPos)
        raf.write(ptr)
        return true
    }

    private fun newEntry(tag: Int, valuePos: Long, le: Boolean): ByteArray {
        val raw = ByteArray(12)
        raw.writeU16(0, tag, le)
        raw.writeU16(2, TYPE_LONG, le)
        raw.writeU32(4, 2L, le)
        raw.writeU32(8, valuePos, le)
        return raw
    }

    private fun readIfd(io: TiffIo, off: Long): Pair<List<Entry>, Long> {
        val n = io.u16(off)
        val entries = (0 until n).map { i ->
            val pos = off + 2 + 12L * i
            Entry(pos, io.bytes(pos, 12), io.le)
        }
        val next = io.u32(off + 2 + 12L * n)
        return entries to next
    }

    /** Reads an entry's values as unsigned numbers (SHORT, LONG or IFD types). */
    private fun longsOf(io: TiffIo, e: Entry): LongArray? {
        val size = when (e.type) {
            TYPE_SHORT -> 2
            TYPE_LONG, TYPE_IFD -> 4
            else -> return null
        }
        val count = e.count.toInt()
        val total = size * count
        val data = if (total <= 4) e.raw.copyOfRange(8, 8 + total)
        else io.bytes(e.raw.readU32(8, io.le), total)
        return LongArray(count) { i ->
            if (size == 2) data.readU16(i * 2, io.le).toLong() else data.readU32(i * 4, io.le)
        }
    }

    private fun align2(v: Long): Long = if (v % 2 == 0L) v else v + 1

    /** Reads and writes TIFF values in the file's byte order. */
    private class TiffIo(val raf: RandomAccessFile, val le: Boolean) {
        fun bytes(pos: Long, n: Int): ByteArray {
            val a = ByteArray(n)
            raf.seek(pos)
            raf.readFully(a)
            return a
        }
        fun u16(pos: Long): Int = bytes(pos, 2).readU16(0, le)
        fun u32(pos: Long): Long = bytes(pos, 4).readU32(0, le)
    }
}

private fun ByteArray.readU16(off: Int, le: Boolean): Int {
    val a = this[off].toInt() and 0xFF
    val b = this[off + 1].toInt() and 0xFF
    return if (le) a or (b shl 8) else (a shl 8) or b
}

private fun ByteArray.readU32(off: Int, le: Boolean): Long {
    val b0 = this[off].toLong() and 0xFF
    val b1 = this[off + 1].toLong() and 0xFF
    val b2 = this[off + 2].toLong() and 0xFF
    val b3 = this[off + 3].toLong() and 0xFF
    return if (le) b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    else (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
}

private fun ByteArray.writeU16(off: Int, v: Int, le: Boolean) {
    if (le) {
        this[off] = v.toByte()
        this[off + 1] = (v shr 8).toByte()
    } else {
        this[off] = (v shr 8).toByte()
        this[off + 1] = v.toByte()
    }
}

private fun ByteArray.writeU32(off: Int, v: Long, le: Boolean) {
    for (i in 0 until 4) {
        val shift = if (le) 8 * i else 8 * (3 - i)
        this[off + i] = ((v shr shift) and 0xFF).toByte()
    }
}
