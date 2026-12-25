package com.cineraw.app.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Writes encoder samples into one container. Timestamps are relative to the first keyframe
 * and in microseconds. Keyframe samples are marked.
 */
interface ClipWriter {
    fun writeSample(buf: ByteBuffer, offset: Int, size: Int, ptsUs: Long, keyframe: Boolean)

    /** Closes the file so it plays. Returns false when no sample was written. */
    fun finish(): Boolean
}

object ClipWriters {
    /** Opens the writer for [plan.container]. [format] is the encoder's output format (with csd). */
    fun open(fd: FileDescriptor, plan: VideoPlan, format: MediaFormat): ClipWriter =
        when (plan.container) {
            VideoContainer.MOV -> QuickTimeWriter(fd, plan, format)
            VideoContainer.MKV -> MatroskaWriter(fd, plan, format)
            else -> MediaMuxerWriter(fd, format)
        }
}

/** Copies one sample out of a codec buffer. The source buffer's position is left unchanged. */
private fun sampleBytes(buf: ByteBuffer, offset: Int, size: Int): ByteArray {
    val d = buf.duplicate()
    d.limit(offset + size)
    d.position(offset)
    val out = ByteArray(size)
    d.get(out)
    return out
}

/** MP4 through the platform muxer. Used for the MP4 container. */
class MediaMuxerWriter(fd: FileDescriptor, format: MediaFormat) : ClipWriter {
    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val track: Int
    private var samples = 0

    init {
        track = muxer.addTrack(format)
        muxer.start()
    }

    override fun writeSample(buf: ByteBuffer, offset: Int, size: Int, ptsUs: Long, keyframe: Boolean) {
        val info = MediaCodec.BufferInfo()
        info.set(offset, size, ptsUs, if (keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        val d = buf.duplicate()
        d.limit(offset + size)
        d.position(offset)
        muxer.writeSampleData(track, d, info)
        samples++
    }

    override fun finish(): Boolean {
        if (samples == 0) {
            try {
                muxer.release()
            } catch (_: Exception) {
            }
            return false
        }
        return try {
            muxer.stop()
            muxer.release()
            true
        } catch (e: Exception) {
            try {
                muxer.release()
            } catch (_: Exception) {
            }
            false
        }
    }
}

/** Codec configuration record and NAL helpers shared by MOV and MKV. */
object CodecConfig {
    /** Splits Annex B data into NAL payloads (start codes removed). */
    fun nalPayloads(data: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var i = 0
        val n = data.size
        fun startCodeAt(p: Int): Int = when {
            p + 3 <= n && data[p] == 0.toByte() && data[p + 1] == 0.toByte() && data[p + 2] == 1.toByte() -> 3
            else -> 0
        }
        // Find the first start code.
        var start = -1
        while (i + 3 <= n) {
            if (startCodeAt(i) == 3) {
                start = i + 3
                i += 3
                break
            }
            i++
        }
        if (start < 0) return out
        while (true) {
            var next = -1
            var j = start
            while (j + 3 <= n) {
                if (startCodeAt(j) == 3) {
                    next = j
                    break
                }
                j++
            }
            var end = if (next >= 0) next else n
            // A 4-byte start code leaves a zero byte before the next start code. Trim it.
            while (end > start && data[end - 1] == 0.toByte()) end--
            if (end > start) out += data.copyOfRange(start, end)
            if (next < 0) break
            start = next + 3
        }
        return out
    }

    /** Annex B → 4-byte length-prefixed NAL units, as MOV and MKV store them. */
    fun toLengthPrefixed(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + 64)
        for (nal in nalPayloads(data)) {
            val len = nal.size
            out.write(len ushr 24)
            out.write(len ushr 16)
            out.write(len ushr 8)
            out.write(len)
            out.write(nal)
        }
        return out.toByteArray()
    }

    fun csd0(format: MediaFormat): ByteArray? {
        val bb = format.getByteBuffer("csd-0") ?: return null
        val d = bb.duplicate()
        d.rewind()
        val out = ByteArray(d.remaining())
        d.get(out)
        return out
    }

    /**
     * HEVCDecoderConfigurationRecord (hvcC). Profile, tier, level and the constraint bytes come
     * from the SPS. Bit depth comes from the plan.
     */
    fun hvcC(csd: ByteArray, bitDepth: Int): ByteArray? {
        val nals = nalPayloads(csd)
        fun typeOf(nal: ByteArray) = (nal[0].toInt() shr 1) and 0x3F
        val vps = nals.filter { typeOf(it) == 32 }
        val sps = nals.filter { typeOf(it) == 33 }
        val pps = nals.filter { typeOf(it) == 34 }
        val sps0 = sps.firstOrNull() ?: return null
        if (sps0.size < 15) return null
        val o = Out()
        o.u8(1)
        // SPS: 2-byte NAL header, one byte of VPS id, sub-layer count and nesting,
        // then profile_tier_level from byte 3.
        o.bytes(sps0, 3, 1)
        o.bytes(sps0, 4, 4)
        o.bytes(sps0, 8, 6)
        o.u8(sps0[14].toInt() and 0xFF)
        o.u16(0xF000)
        o.u8(0xFC)
        o.u8(0xFC or 1)
        o.u8(0xF8 or (bitDepth - 8))
        o.u8(0xF8 or (bitDepth - 8))
        o.u16(0)
        o.u8(0x0F)
        val arrays = listOf(32 to vps, 33 to sps, 34 to pps).filter { it.second.isNotEmpty() }
        o.u8(arrays.size)
        for ((type, list) in arrays) {
            o.u8(0x80 or type)
            o.u16(list.size)
            for (nal in list) {
                o.u16(nal.size)
                o.bytes(nal, 0, nal.size)
            }
        }
        return o.toByteArray()
    }

    /** AVCDecoderConfigurationRecord (avcC). */
    fun avcC(csd: ByteArray): ByteArray? {
        val nals = nalPayloads(csd)
        val sps = nals.filter { (it[0].toInt() and 0x1F) == 7 }
        val pps = nals.filter { (it[0].toInt() and 0x1F) == 8 }
        val sps0 = sps.firstOrNull() ?: return null
        if (sps0.size < 4) return null
        val o = Out()
        o.u8(1)
        o.u8(sps0[1].toInt() and 0xFF)
        o.u8(sps0[2].toInt() and 0xFF)
        o.u8(sps0[3].toInt() and 0xFF)
        o.u8(0xFF)
        o.u8(0xE0 or sps.size)
        for (nal in sps) {
            o.u16(nal.size)
            o.bytes(nal, 0, nal.size)
        }
        o.u8(pps.size)
        for (nal in pps) {
            o.u16(nal.size)
            o.bytes(nal, 0, nal.size)
        }
        return o.toByteArray()
    }
}

/** Big-endian byte builder. */
class Out {
    private val bos = ByteArrayOutputStream()

    fun u8(v: Int): Out {
        bos.write(v and 0xFF)
        return this
    }

    fun u16(v: Int): Out {
        u8(v ushr 8)
        return u8(v)
    }

    fun u24(v: Int): Out {
        u8(v ushr 16)
        u8(v ushr 8)
        return u8(v)
    }

    fun u32(v: Long): Out {
        u8((v ushr 24).toInt())
        u8((v ushr 16).toInt())
        u8((v ushr 8).toInt())
        return u8(v.toInt())
    }

    fun u32(v: Int): Out = u32(v.toLong() and 0xFFFFFFFFL)

    fun u64(v: Long): Out {
        u32(v ushr 32)
        return u32(v and 0xFFFFFFFFL)
    }

    fun bytes(b: ByteArray): Out {
        bos.write(b)
        return this
    }

    fun bytes(b: ByteArray, offset: Int, len: Int): Out {
        bos.write(b, offset, len)
        return this
    }

    fun ascii(s: String): Out = bytes(s.toByteArray(Charsets.US_ASCII))

    fun toByteArray(): ByteArray = bos.toByteArray()
}

/** Makes an ISO-BMFF / QuickTime box: size, four-character type, payload. */
private fun box(type: String, payload: ByteArray): ByteArray {
    val size = 8 + payload.size
    return Out().u32(size).ascii(type).bytes(payload).toByteArray()
}

private fun cat(vararg parts: ByteArray): ByteArray {
    val o = Out()
    for (p in parts) o.bytes(p)
    return o.toByteArray()
}

private val MATRIX_IDENTITY: ByteArray = Out()
    .u32(0x00010000L).u32(0).u32(0)
    .u32(0).u32(0x00010000L).u32(0)
    .u32(0).u32(0).u32(0x40000000L)
    .toByteArray()

/**
 * QuickTime .mov writer. Samples go in one mdat as they arrive, with the mdat size filled in at
 * the end. The moov index (with sample sizes, offsets, keyframes and timing) is written last.
 * Video timing uses a 90 kHz track timescale.
 */
class QuickTimeWriter(fd: FileDescriptor, private val plan: VideoPlan, format: MediaFormat) : ClipWriter {
    private val ch: FileChannel = FileOutputStream(fd).channel
    private val isHevc = plan.codec != VideoCodec.AVC_8
    private val config: ByteArray
    private val sampleSizes = ArrayList<Long>()
    private val sampleOffsets = ArrayList<Long>()
    private val ticks = ArrayList<Long>()
    private val keyIndex = ArrayList<Int>()
    private var pos = 0L

    init {
        val csd = CodecConfig.csd0(format) ?: throw IllegalStateException("encoder gave no config")
        val bitDepth = if (plan.tenBit) 10 else 8
        config = (if (isHevc) CodecConfig.hvcC(csd, bitDepth) else CodecConfig.avcC(csd))
            ?: throw IllegalStateException("could not read the encoder config")
        // ftyp, then an mdat header with a 64-bit size that is filled in at finish().
        val ftyp = box("ftyp", Out().ascii("qt  ").u32(0).ascii("qt  ").toByteArray())
        writeAll(ftyp)
        writeAll(Out().u32(1).ascii("mdat").u64(0).toByteArray())
    }

    private fun writeAll(bytes: ByteArray) {
        writeAll(java.nio.ByteBuffer.wrap(bytes))
    }

    private fun writeAll(bb: java.nio.ByteBuffer) {
        while (bb.hasRemaining()) {
            pos += ch.write(bb).toLong()
        }
    }

    override fun writeSample(buf: ByteBuffer, offset: Int, size: Int, ptsUs: Long, keyframe: Boolean) {
        val data = CodecConfig.toLengthPrefixed(sampleBytes(buf, offset, size))
        if (keyframe) keyIndex += sampleSizes.size
        sampleOffsets += pos
        sampleSizes += data.size.toLong()
        ticks += ptsUs * 9L / 100L  // µs → 90 kHz
        writeAll(java.nio.ByteBuffer.wrap(data))
    }

    override fun finish(): Boolean {
        val n = sampleSizes.size
        if (n == 0) return false
        val mdatEnd = pos
        // Fill in the mdat size (header is 16 bytes at offset 20, after ftyp).
        val hdr = Out().u32(1).ascii("mdat").u64(mdatEnd - FTYP_SIZE).toByteArray()
        ch.position(FTYP_SIZE)
        ch.write(java.nio.ByteBuffer.wrap(hdr))
        ch.position(mdatEnd)
        pos = mdatEnd
        val moov = buildMoov(n)
        writeAll(moov)
        ch.force(false)
        return true
    }

    private fun buildMoov(n: Int): ByteArray {
        // Decode order is the order samples were written. Presentation order is the sorted
        // timestamps, which is what the decode timestamps become when there are no reordered frames.
        val pts = ticks.toLongArray()
        val dts = pts.sortedArray()
        val deltas = LongArray(n)
        for (i in 0 until n - 1) deltas[i] = dts[i + 1] - dts[i]
        deltas[n - 1] = if (n > 1) deltas[n - 2] else 3000L
        val trackDuration = dts[n - 1] + deltas[n - 1]
        val movieDuration = trackDuration * 1000L / 90000L
        val width = plan.width
        val height = plan.height

        val mvhd = box(
            "mvhd",
            Out().u32(0).u32(0).u32(0).u32(1000L).u32(movieDuration)
                .u32(0x00010000L).u16(0x0100).u16(0).u64(0)
                .bytes(MATRIX_IDENTITY)
                .u32(0).u32(0).u32(0).u32(0).u32(0).u32(0)
                .u32(2L)
                .toByteArray()
        )
        val tkhd = box(
            "tkhd",
            Out().u32(3L).u32(0).u32(0).u32(1L).u32(0).u32(movieDuration)
                .u64(0).u16(0).u16(0).u16(0).u16(0)
                .bytes(MATRIX_IDENTITY)
                .u32((width.toLong() shl 16)).u32((height.toLong() shl 16))
                .toByteArray()
        )
        val mdhd = box(
            "mdhd",
            Out().u32(0).u32(0).u32(0).u32(90000L).u32(trackDuration).u16(0x55C4).u16(0).toByteArray()
        )
        val hdlr = box(
            "hdlr",
            Out().u32(0).u32(0).ascii("vide").u32(0).u32(0).u32(0)
                .ascii("CineRaw").u8(0).toByteArray()
        )
        val vmhd = box("vmhd", Out().u32(1L).u16(0).u16(0).u16(0).u16(0).toByteArray())
        val dref = box("dref", Out().u32(0).u32(1).bytes(box("url ", Out().u32(1L).toByteArray())).toByteArray())
        val dinf = box("dinf", dref)

        // Sample entry: hvc1 or avc1, with the config record and a colr box.
        val colr = box(
            "colr",
            Out().ascii("nclx")
                .u16(primaries())
                .u16(transfer())
                .u16(matrix())
                .u8(0)
                .toByteArray()
        )
        val entry = box(
            if (isHevc) "hvc1" else "avc1",
            Out().bytes(ByteArray(6)).u16(1).u16(0).u16(0).u32(0).u32(0).u32(0)
                .u16(width).u16(height)
                .u32(0x00480000L).u32(0x00480000L).u32(0)
                .u16(1).bytes(ByteArray(32)).u16(0x0018).u16(0xFFFF)
                .bytes(box(if (isHevc) "hvcC" else "avcC", config))
                .bytes(colr)
                .toByteArray()
        )
        val stsd = box("stsd", Out().u32(0).u32(1).bytes(entry).toByteArray())

        // stts from decode timestamps. ctts from presentation minus decode (version 1, signed).
        val deltaRuns = runs(deltas.toList())
        val stts = box(
            "stts",
            Out().u32(0).u32(deltaRuns.size).also { o ->
                for ((c, v) in deltaRuns) o.u32(c.toLong()).u32(v)
            }.toByteArray()
        )
        val offsetList = List(n) { pts[it] - dts[it] }
        val ctts: ByteArray? = if (offsetList.any { it != 0L }) {
            val offRuns = runs(offsetList)
            box(
                "ctts",
                Out().u8(1).u24(0).u32(offRuns.size).also { o ->
                    for ((c, v) in offRuns) o.u32(c.toLong()).u32(v.toInt())
                }.toByteArray()
            )
        } else {
            null
        }
        val stss = box(
            "stss",
            Out().u32(0).u32(keyIndex.size).also { o -> keyIndex.forEach { o.u32((it + 1).toLong()) } }.toByteArray()
        )
        val stsc = box("stsc", Out().u32(0).u32(1).u32(1).u32(1).u32(1).toByteArray())
        val stsz = box(
            "stsz",
            Out().u32(0).u32(0).u32(n).also { o -> sampleSizes.forEach { o.u32(it) } }.toByteArray()
        )
        val co64 = box(
            "co64",
            Out().u32(0).u32(n).also { o -> sampleOffsets.forEach { o.u64(it) } }.toByteArray()
        )
        val stbl = box(
            "stbl",
            cat(
                stsd,
                stts,
                ctts ?: ByteArray(0),
                stss,
                stsc,
                stsz,
                co64
            )
        )
        val minf = box("minf", cat(vmhd, dinf, stbl))
        val mdia = box("mdia", cat(mdhd, hdlr, minf))
        val trak = box("trak", cat(tkhd, mdia))
        return box("moov", cat(mvhd, trak))
    }

    private fun primaries(): Int = if (plan.colour == VideoColour.REC2020) 9 else 1
    private fun transfer(): Int = if (plan.colour == VideoColour.REC2020) 18 else 1
    private fun matrix(): Int = if (plan.colour == VideoColour.REC2020) 9 else 1

    /** Run-length table of equal consecutive values: (count, value). */
    private fun runs(values: List<Long>): List<Pair<Int, Long>> {
        val out = ArrayList<Pair<Int, Long>>()
        for (v in values) {
            if (out.isNotEmpty() && out.last().second == v) {
                out[out.size - 1] = (out.last().first + 1) to v
            } else {
                out += 1 to v
            }
        }
        return out
    }

    companion object {
        private const val FTYP_SIZE = 20L
    }
}

/**
 * Matroska (.mkv) writer. Writes a streaming segment with an unknown size, so no seek-back is
 * needed. Frames are grouped into clusters that start at each keyframe. A cluster is written
 * when the next keyframe arrives or when it grows past [MAX_CLUSTER_BYTES].
 */
class MatroskaWriter(fd: FileDescriptor, private val plan: VideoPlan, format: MediaFormat) : ClipWriter {
    private val ch: FileChannel = FileOutputStream(fd).channel
    private val isHevc = plan.codec != VideoCodec.AVC_8
    private val config: ByteArray
    private var clusterStartUs = -1L
    private val pending = ByteArrayOutputStream()
    private var samples = 0

    init {
        val csd = CodecConfig.csd0(format) ?: throw IllegalStateException("encoder gave no config")
        val bitDepth = if (plan.tenBit) 10 else 8
        config = (if (isHevc) CodecConfig.hvcC(csd, bitDepth) else CodecConfig.avcC(csd))
            ?: throw IllegalStateException("could not read the encoder config")
        writeRaw(ebmlHeader())
        // Segment with unknown size, then the header elements.
        writeRaw(byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67, 0x01, -1, -1, -1, -1, -1, -1, -1))
        writeRaw(info())
        writeRaw(tracks())
    }

    private fun writeRaw(b: ByteArray) {
        val bb = ByteBuffer.wrap(b)
        while (bb.hasRemaining()) ch.write(bb)
    }

    override fun writeSample(buf: ByteBuffer, offset: Int, size: Int, ptsUs: Long, keyframe: Boolean) {
        if (keyframe) {
            flushCluster()
            clusterStartUs = ptsUs
        }
        if (clusterStartUs < 0) return  // no keyframe yet; the recorder already waits for one
        val payload = CodecConfig.toLengthPrefixed(sampleBytes(buf, offset, size))
        val rel = Math.round(ptsUs / 1000.0) - Math.round(clusterStartUs / 1000.0)
        val rel16 = rel.coerceIn(-32768L, 32767L).toInt()
        val header = byteArrayOf(
            0x81.toByte(),
            (rel16 ushr 8).toByte(),
            rel16.toByte(),
            if (keyframe) 0x80.toByte() else 0x00.toByte()
        )
        pending.write(header)
        pending.write(payload)
        samples++
        if (pending.size() > MAX_CLUSTER_BYTES) flushCluster()
    }

    private fun flushCluster() {
        if (pending.size() == 0 || clusterStartUs < 0) {
            pending.reset()
            return
        }
        val timecodeMs = Math.round(clusterStartUs / 1000.0)
        val body = Out()
            .bytes(element(TIMECODE, uint(timecodeMs, 8)))
            .bytes(pending.toByteArray())
            .toByteArray()
        writeRaw(Out().bytes(CLUSTER).bytes(vintSize8(body.size.toLong())).bytes(body).toByteArray())
        pending.reset()
    }

    override fun finish(): Boolean {
        flushCluster()
        try {
            ch.force(false)
        } catch (_: Exception) {
        }
        return samples > 0
    }

    private fun ebmlHeader(): ByteArray {
        val body = Out()
            .bytes(element(byteArrayOf(0x42, 0x86.toByte()), uint(1, 1)))
            .bytes(element(byteArrayOf(0x42, 0xF7.toByte()), uint(1, 1)))
            .bytes(element(byteArrayOf(0x42, 0xF2.toByte()), uint(4, 1)))
            .bytes(element(byteArrayOf(0x42, 0xF3.toByte()), uint(8, 1)))
            .bytes(element(byteArrayOf(0x42, 0x82.toByte()), "matroska".toByteArray()))
            .bytes(element(byteArrayOf(0x42, 0x87.toByte()), uint(4, 1)))
            .bytes(element(byteArrayOf(0x42, 0x85.toByte()), uint(2, 1)))
            .toByteArray()
        return element(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()), body)
    }

    private fun info(): ByteArray {
        val body = Out()
            .bytes(element(byteArrayOf(0x2A, 0xD7.toByte(), 0xB1.toByte()), uint(1_000_000, 4)))
            .bytes(element(byteArrayOf(0x4D, 0x80.toByte()), "CineRaw".toByteArray()))
            .bytes(element(byteArrayOf(0x57, 0x41), "CineRaw".toByteArray()))
            .toByteArray()
        return element(byteArrayOf(0x15, 0x49, 0xA9.toByte(), 0x66), body)
    }

    private fun tracks(): ByteArray {
        val bt709 = plan.colour != VideoColour.REC2020
        val colour = Out()
            .bytes(element(byteArrayOf(0x55, 0xB1.toByte()), uint((if (bt709) 1 else 9).toLong(), 1)))
            .bytes(element(byteArrayOf(0x55, 0xBA.toByte()), uint((if (bt709) 1 else 18).toLong(), 1)))
            .bytes(element(byteArrayOf(0x55, 0xBB.toByte()), uint((if (bt709) 1 else 9).toLong(), 1)))
            .bytes(element(byteArrayOf(0x55, 0xB9.toByte()), uint(1, 1)))
            .toByteArray()
        val video = Out()
            .bytes(element(byteArrayOf(0xB0.toByte()), uint(plan.width.toLong(), 2)))
            .bytes(element(byteArrayOf(0xBA.toByte()), uint(plan.height.toLong(), 2)))
            .bytes(element(byteArrayOf(0x55, 0xB0.toByte()), colour))
            .toByteArray()
        val entry = Out()
            .bytes(element(byteArrayOf(0xD7.toByte()), uint(1, 1)))
            .bytes(element(byteArrayOf(0x73, 0xC5.toByte()), uint(1, 1)))
            .bytes(element(byteArrayOf(0x83.toByte()), uint(1, 1)))
            .bytes(element(byteArrayOf(0x88.toByte()), uint(1, 1)))
            .bytes(element(byteArrayOf(0x9C.toByte()), uint(0, 1)))
            .bytes(element(byteArrayOf(0x86.toByte()), (if (isHevc) "V_MPEGH/ISO/HEVC" else "V_MPEG4/ISO/AVC").toByteArray()))
            .bytes(element(byteArrayOf(0x63, 0xA2.toByte()), config))
            .bytes(element(byteArrayOf(0xE0.toByte()), video))
            .toByteArray()
        return element(byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B), element(byteArrayOf(0xAE.toByte()), entry))
    }

    companion object {
        private val CLUSTER = byteArrayOf(0x1F, 0x43, 0xB6.toByte(), 0x75)
        private val TIMECODE = byteArrayOf(0xE7.toByte())
        private const val MAX_CLUSTER_BYTES = 16 * 1024 * 1024

        /** EBML element: id, 8-byte size, data. */
        private fun element(id: ByteArray, data: ByteArray): ByteArray =
            Out().bytes(id).bytes(vintSize8(data.size.toLong())).bytes(data).toByteArray()

        /** EBML size as an 8-byte vint (0x01 marker followed by 56 bits). */
        private fun vintSize8(n: Long): ByteArray {
            val o = Out().u8(0x01)
            for (shift in 48 downTo 0 step 8) o.u8(((n ushr shift) and 0xFF).toInt())
            return o.toByteArray()
        }

        private fun uint(v: Long, bytes: Int): ByteArray {
            val o = Out()
            for (shift in (bytes - 1) * 8 downTo 0 step 8) o.u8(((v ushr shift) and 0xFF).toInt())
            return o.toByteArray()
        }
    }
}
