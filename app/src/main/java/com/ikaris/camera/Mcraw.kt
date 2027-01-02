package com.ikaris.camera

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/*
 * MCRAW container (version 3) and frame compression type 7, written to match the
 * Apache-2.0 reference decoder at github.com/mirsadm/motioncam-decoder.
 * No Android imports, so it can be tested on a computer.
 */

private const val INDEX_MAGIC = 0x8A905612.toInt()
private const val BUFFER_INDEX = 0
private const val BUFFER_INDEX_DATA = 1
private const val BUFFER = 2
private const val METADATA = 3
private const val AUDIO_INDEX = 4
private const val AUDIO_DATA = 5
private const val AUDIO_METADATA = 6

object FrameCodec {
    /** Largest possible output for a frame. */
    fun bound(width: Int, height: Int) = 16 + width * height * 2 + width * height / 8 + 4096

    /** Width must be a multiple of 64 and height a multiple of 4. Returns the encoded length. */
    fun encode(pixels: ShortArray, width: Int, height: Int, out: ByteArray): Int {
        require(width % 64 == 0 && height % 4 == 0)
        val blocks = width / 64 * (height / 4) * 4
        val bits = IntArray((blocks + 63) / 64 * 64)
        val refs = IntArray(bits.size)
        val channels = Array(4) { IntArray(64) }
        var at = 16
        var index = 0
        for (y in 0 until height step 4) {
            for (x in 0 until width step 64) {
                // Each channel holds one Bayer colour: 32 values from each of two rows
                for (c in 0 until 4) {
                    val first = (y + (c shr 1)) * width + x + (c and 1)
                    val second = first + 2 * width
                    val v = channels[c]
                    for (i in 0 until 32) {
                        v[i] = pixels[first + i * 2].toInt() and 0xFFFF
                        v[32 + i] = pixels[second + i * 2].toInt() and 0xFFFF
                    }
                }
                for (c in 0 until 4) {
                    val v = channels[c]
                    var low = v[0]
                    var high = v[0]
                    for (i in 1 until 64) {
                        if (v[i] < low) low = v[i]
                        if (v[i] > high) high = v[i]
                    }
                    val ref = minOf(low, 4095)
                    val width2 = widthFor(high - ref)
                    for (i in 0 until 64) v[i] -= ref
                    at = writeBlock(v, width2, out, at)
                    bits[index] = width2
                    refs[index] = ref
                    index++
                }
            }
        }
        val bitsOffset = at
        at = writeStream(bits, out, at)
        val refsOffset = at
        at = writeStream(refs, out, at)
        putInt(out, 0, width)
        putInt(out, 4, height)
        putInt(out, 8, bitsOffset)
        putInt(out, 12, refsOffset)
        return at
    }

    private fun widthFor(range: Int) = when {
        range == 0 -> 0
        range < 4 -> 2
        range < 16 -> 4
        range < 256 -> 8
        range < 1024 -> 10
        else -> 16
    }

    private fun putInt(out: ByteArray, at: Int, v: Int) {
        for (i in 0 until 4) out[at + i] = (v ushr (8 * i)).toByte()
    }

    /** A list of small numbers, itself stored in blocks of 64. */
    private fun writeStream(values: IntArray, out: ByteArray, start: Int): Int {
        putInt(out, start, values.size)
        var at = start + 4
        val v = IntArray(64)
        for (base in values.indices step 64) {
            var low = values[base]
            var high = values[base]
            for (i in 0 until 64) {
                low = minOf(low, values[base + i])
                high = maxOf(high, values[base + i])
            }
            val ref = minOf(low, 4095)
            val width = widthFor(high - ref)
            for (i in 0 until 64) v[i] = values[base + i] - ref
            // Header: 4 bits of width and 12 bits of reference
            val code = if (width == 16) 12 else width
            out[at++] = ((code shl 4) or (ref shr 8)).toByte()
            out[at++] = ref.toByte()
            at = writeBlock(v, width, out, at)
        }
        return at
    }

    private fun writeBlock(v: IntArray, width: Int, out: ByteArray, start: Int): Int {
        var at = start
        when (width) {
            0 -> {}
            2 -> for (g in 0 until 2) for (j in 0 until 8) {
                val b = g * 32 + j
                out[at++] = (v[b] or (v[b + 8] shl 2) or (v[b + 16] shl 4) or (v[b + 24] shl 6)).toByte()
            }
            4 -> for (g in 0 until 4) for (j in 0 until 8) {
                out[at++] = (v[g * 16 + j] or (v[g * 16 + 8 + j] shl 4)).toByte()
            }
            8 -> for (i in 0 until 64) out[at++] = v[i].toByte()
            10 -> for (half in 0 until 2) {
                val b = half * 32
                for (k in 0 until 32) out[at++] = v[b + k].toByte()
                for (j in 0 until 8) out[at++] = ((v[b + j] shr 8) or ((v[b + 8 + j] shr 8) shl 2) or
                    ((v[b + 16 + j] shr 8) shl 4) or ((v[b + 24 + j] shr 8) shl 6)).toByte()
            }
            else -> for (i in 0 until 64) {
                out[at++] = v[i].toByte()
                out[at++] = (v[i] shr 8).toByte()
            }
        }
        return at
    }

    private fun getInt(data: ByteArray, at: Int) = (data[at].toInt() and 255) or
        ((data[at + 1].toInt() and 255) shl 8) or ((data[at + 2].toInt() and 255) shl 16) or
        ((data[at + 3].toInt() and 255) shl 24)

    private fun readBlock(data: ByteArray, start: Int, width: Int, v: IntArray): Int {
        var at = start
        fun next() = data[at++].toInt() and 255
        when (width) {
            0 -> v.fill(0)
            2 -> for (g in 0 until 2) for (j in 0 until 8) {
                val p = next()
                for (k in 0 until 4) v[g * 32 + k * 8 + j] = (p shr (2 * k)) and 3
            }
            4 -> for (g in 0 until 4) for (j in 0 until 8) {
                val p = next()
                v[g * 16 + j] = p and 15
                v[g * 16 + 8 + j] = p shr 4
            }
            8 -> for (i in 0 until 64) v[i] = next()
            10 -> for (half in 0 until 2) {
                val b = half * 32
                for (k in 0 until 32) v[b + k] = next()
                for (j in 0 until 8) {
                    val p = next()
                    for (k in 0 until 4) v[b + k * 8 + j] = v[b + k * 8 + j] or (((p shr (2 * k)) and 3) shl 8)
                }
            }
            12, 16 -> for (i in 0 until 64) v[i] = next() or (next() shl 8)
            else -> error("This clip uses a packing Ikaris cannot read (width $width)")
        }
        return at
    }

    private fun readStream(data: ByteArray, start: Int): IntArray {
        val values = IntArray(getInt(data, start))
        var at = start + 4
        val v = IntArray(64)
        for (base in values.indices step 64) {
            val first = data[at++].toInt() and 255
            val ref = ((first and 15) shl 8) or (data[at++].toInt() and 255)
            at = readBlock(data, at, first shr 4, v)
            for (i in 0 until 64) values[base + i] = v[i] + ref
        }
        return values
    }

    fun decode(data: ByteArray, width: Int, height: Int, pixels: ShortArray) {
        require(getInt(data, 0) == width && getInt(data, 4) == height && width % 64 == 0) { "Unexpected frame size" }
        val bits = readStream(data, getInt(data, 8))
        val refs = readStream(data, getInt(data, 12))
        val v = IntArray(64)
        var at = 16
        var index = 0
        for (y in 0 until height step 4) for (x in 0 until width step 64) for (c in 0 until 4) {
            at = readBlock(data, at, bits[index], v)
            val first = (y + (c shr 1)) * width + x + (c and 1)
            val second = first + 2 * width
            for (i in 0 until 32) {
                pixels[first + i * 2] = (v[i] + refs[index]).toShort()
                pixels[second + i * 2] = (v[32 + i] + refs[index]).toShort()
            }
            index++
        }
    }
}

/** Writes sequentially, so any output stream works. */
class McrawWriter(private val out: OutputStream, cameraJson: String) {
    private var position = 0L
    private val frames = ArrayList<LongArray>()
    private val audio = ArrayList<LongArray>()

    init {
        write(byteArrayOf('M'.code.toByte(), 'O'.code.toByte(), 'T'.code.toByte(), 'I'.code.toByte(),
            'O'.code.toByte(), 'N'.code.toByte(), ' '.code.toByte(), 3))
        item(METADATA, cameraJson.toByteArray())
    }

    private fun write(data: ByteArray, length: Int = data.size) {
        out.write(data, 0, length)
        position += length
    }

    private fun little(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun item(type: Int, data: ByteArray, length: Int = data.size) {
        write(little(8).putInt(type).putInt(length).array())
        write(data, length)
    }

    private fun offsets(list: List<LongArray>, buffer: ByteBuffer): ByteArray {
        list.forEach { buffer.putLong(it[0]).putLong(it[1]) }
        return buffer.array()
    }

    fun frame(data: ByteArray, length: Int, json: String, timestamp: Long) {
        frames.add(longArrayOf(position, timestamp))
        item(BUFFER, data, length)
        item(METADATA, json.toByteArray())
    }

    /** 16-bit PCM. */
    fun audio(data: ByteArray, timestamp: Long) {
        audio.add(longArrayOf(position, timestamp))
        item(AUDIO_DATA, data)
        item(AUDIO_METADATA, little(8).putLong(timestamp).array())
    }

    fun finish(startMillis: Long) {
        item(AUDIO_INDEX, offsets(audio, little(16 + audio.size * 16).putLong(audio.size.toLong()).putLong(startMillis)))
        val indexAt = position + 8
        item(BUFFER_INDEX_DATA, offsets(frames, little(frames.size * 16)))
        item(BUFFER_INDEX, little(16).putInt(INDEX_MAGIC).putInt(frames.size).putLong(indexAt).array())
        out.flush()
    }
}

class McrawReader(private val channel: FileChannel) {
    val cameraJson: String
    /** Offset and timestamp of each frame, in time order. */
    val frames: List<LongArray>
    val audio: List<LongArray>

    init {
        val header = read(0, 8)
        require(String(header.array(), 0, 7) == "MOTION " && header.get(7).toInt() == 3) { "Not an MCRAW file" }
        cameraJson = String(itemAt(8, METADATA))
        val tail = read(channel.size() - 24, 24)
        require(tail.getInt(0) == BUFFER_INDEX && tail.getInt(8) == INDEX_MAGIC) { "The clip has no index" }
        val count = tail.getInt(12)
        frames = offsetList(tail.getLong(16), count).sortedBy { it[1] }

        var found = emptyList<LongArray>()
        var at = frames.maxOfOrNull { it[0] } ?: channel.size()
        while (at + 8 <= channel.size()) {
            val item = read(at, 8)
            val type = item.getInt(0)
            if (type == AUDIO_INDEX) {
                found = offsetList(at + 24, read(at + 8, 8).getLong(0).toInt())
                break
            }
            if (type != BUFFER && type != METADATA && type != AUDIO_DATA && type != AUDIO_METADATA) break
            at += 8 + item.getInt(4)
        }
        audio = found
    }

    private fun read(at: Long, size: Int): ByteBuffer {
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        while (buffer.hasRemaining()) {
            val n = channel.read(buffer, at + buffer.position())
            require(n > 0) { "The clip is cut short" }
        }
        buffer.flip()
        return buffer
    }

    private fun offsetList(at: Long, count: Int): List<LongArray> {
        val data = read(at, count * 16)
        return List(count) { longArrayOf(data.getLong(it * 16), data.getLong(it * 16 + 8)) }
    }

    private fun itemAt(at: Long, type: Int): ByteArray {
        val item = read(at, 8)
        require(item.getInt(0) == type) { "Unexpected item in the clip" }
        return read(at + 8, item.getInt(4)).array()
    }

    /** Compressed pixels and the frame's JSON. */
    fun frame(index: Int): Pair<ByteArray, String> {
        val at = frames[index][0]
        val data = itemAt(at, BUFFER)
        return data to String(itemAt(at + 8 + data.size, METADATA))
    }

    fun audioChunk(index: Int) = itemAt(audio[index][0], AUDIO_DATA)
}

/** 3x3 colour maths, row major. */
object ColorMath {
    fun multiply(a: FloatArray, b: FloatArray) = FloatArray(9) { i ->
        (0 until 3).fold(0f) { sum, k -> sum + a[i / 3 * 3 + k] * b[k * 3 + i % 3] }
    }

    fun inverse(m: FloatArray): FloatArray {
        val (a, b, c) = Triple(m[0], m[1], m[2])
        val (d, e, f) = Triple(m[3], m[4], m[5])
        val (g, h, i) = Triple(m[6], m[7], m[8])
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        return floatArrayOf((e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det,
            (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det,
            (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det)
    }

    val D50_TO_D65 = floatArrayOf(0.9555766f, -0.0230393f, 0.0631636f, -0.0282895f, 1.0099416f, 0.0210077f,
        0.0122982f, -0.0204830f, 1.3299098f)

    /** XYZ (D65) to each target gamut. */
    val REC709 = floatArrayOf(3.2404542f, -1.5371385f, -0.4985314f, -0.9692660f, 1.8760108f, 0.0415560f,
        0.0556434f, -0.2040259f, 1.0572252f)
    val SGAMUT3_CINE = floatArrayOf(1.8467790f, -0.5259861f, -0.2105452f, -0.4441533f, 1.2594429f, 0.1494000f,
        0.0408554f, 0.0156409f, 0.8682072f)
    val ALEXA_WIDE = floatArrayOf(1.789066f, -0.482534f, -0.200076f, -0.639849f, 1.396400f, 0.194432f,
        -0.041532f, 0.082335f, 0.878868f)
    val V_GAMUT = floatArrayOf(1.589012f, -0.313204f, -0.180965f, -0.534053f, 1.396011f, 0.102458f,
        0.011179f, 0.003194f, 0.905535f)

    /**
     * White-balanced camera RGB to the target gamut. Uses the forward matrix (to XYZ D50),
     * or the inverted colour matrix if there is none. Rows sum to 1 so white stays neutral.
     */
    fun cameraToGamut(forward: FloatArray?, color: FloatArray, neutral: FloatArray, gamut: FloatArray): FloatArray {
        val toXyz = if (forward != null && forward.sum() > 0.5f) multiply(D50_TO_D65, forward)
            else multiply(inverse(color), floatArrayOf(neutral[0], 0f, 0f, 0f, neutral[1], 0f, 0f, 0f, neutral[2]))
        val m = multiply(gamut, toXyz)
        for (row in 0 until 3) {
            val sum = m[row * 3] + m[row * 3 + 1] + m[row * 3 + 2]
            for (col in 0 until 3) m[row * 3 + col] /= sum
        }
        return m
    }
}
