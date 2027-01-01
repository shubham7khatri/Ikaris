package com.ikaris.camera

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.ContentValues
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.Image
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** Everything the DNG header needs about a clip. */
class DngInfo(val width: Int, val height: Int, val bits: Int, val cfa: ByteArray, val black: IntArray,
              val white: Int, val matrix1: IntArray, val matrix2: IntArray, val illuminant1: Int,
              val illuminant2: Int, val neutral: FloatArray, val orientation: Int) {
    val frameBytes get() = width * bits / 8 * height

    /** A DNG file up to the pixel data; each frame is this followed by its pixels. */
    fun header(fps: Double): ByteArray {
        class Entry(val tag: Int, val type: Int, val count: Int, var data: ByteArray)
        fun bytes(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
        fun byte(tag: Int, v: ByteArray) = Entry(tag, 1, v.size, v)
        fun text(tag: Int, v: String) = (v + "\u0000").toByteArray().let { Entry(tag, 2, it.size, it) }
        fun short(tag: Int, vararg v: Int) =
            Entry(tag, 3, v.size, bytes(v.size * 2).apply { v.forEach { putShort(it.toShort()) } }.array())
        fun long(tag: Int, v: Int) = Entry(tag, 4, 1, bytes(4).putInt(v).array())
        fun ratio(tag: Int, type: Int, values: List<Double>) = Entry(tag, type, values.size,
            bytes(values.size * 8).apply { values.forEach { putInt(Math.round(it * 10000).toInt()); putInt(10000) } }.array())

        val entries = listOf(
            long(254, 0), long(256, width), long(257, height), short(258, bits), short(259, 1), short(262, 32803),
            text(271, Build.MANUFACTURER), text(272, Build.MODEL), long(273, 0), short(274, orientation),
            short(277, 1), long(278, height), long(279, frameBytes), short(284, 1),
            short(33421, 2, 2), byte(33422, cfa), byte(50706, byteArrayOf(1, 4, 0, 0)),
            byte(50707, byteArrayOf(1, 1, 0, 0)), text(50708, "${Build.MANUFACTURER} ${Build.MODEL}"),
            short(50713, 2, 2), short(50714, *black), long(50717, white),
            ratio(50721, 10, matrix1.map { it / 10000.0 }), ratio(50722, 10, matrix2.map { it / 10000.0 }),
            ratio(50728, 5, neutral.map { it.toDouble() }), short(50778, illuminant1), short(50779, illuminant2),
            ratio(51044, 10, listOf(fps)))

        var extra = 8 + 2 + entries.size * 12 + 4
        val offsets = entries.map { e ->
            if (e.data.size <= 4) 0 else extra.also { extra += (e.data.size + 1) / 2 * 2 }
        }
        val total = (extra + 15) / 16 * 16
        entries.first { it.tag == 273 }.data = bytes(4).putInt(total).array()
        val out = bytes(total)
        out.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        out.putShort(entries.size.toShort())
        entries.forEachIndexed { i, e ->
            out.putShort(e.tag.toShort()).putShort(e.type.toShort()).putInt(e.count)
            if (e.data.size <= 4) out.put(e.data.copyOf(4)) else out.putInt(offsets[i])
        }
        out.putInt(0)
        entries.forEachIndexed { i, e -> if (e.data.size > 4) { out.position(offsets[i]); out.put(e.data) } }
        return out.array()
    }
}

/**
 * Crops (and in half mode skips every other colour quad of) each RAW frame, packs it,
 * and appends it to one file. Frames are dropped, and counted, if storage falls behind.
 */
class RawRecorder(private val folder: File, val name: String, private val info: DngInfo,
                  private val srcW: Int, private val srcH: Int, private val half: Boolean) {
    private val buffers = (160_000_000 / info.frameBytes).coerceIn(4, 30)
    private val free = ArrayBlockingQueue<ByteArray>(buffers)
    private val full = LinkedBlockingQueue<ByteArray>()
    private val end = ByteArray(0)
    private val step = if (half) 2 else 1
    private val line = ShortArray(info.width * step)
    private var firstTime = 0L
    private var lastTime = 0L
    @Volatile var frames = 0
        private set
    @Volatile var dropped = 0
        private set
    @Volatile var failed: String? = null
        private set
    @Volatile private var open = true
    private val writer: Thread

    init {
        repeat(buffers) { free.add(ByteArray(info.frameBytes)) }
        File(folder, "$name.head").writeBytes(info.header(30.0))
        File(folder, "$name.info").writeText("${info.frameBytes} 0")
        writer = thread {
            try {
                FileOutputStream(File(folder, "$name.raw")).use { out ->
                    while (true) {
                        val frame = full.take()
                        if (frame === end) break
                        out.write(frame)
                        free.add(frame)
                    }
                }
            } catch (e: Exception) {
                failed = e.message ?: "Write failed"
            }
        }
    }

    @Synchronized
    fun accept(image: Image) {
        if (!open || failed != null) return
        val frame = free.poll()
        if (frame == null) {
            dropped++
            return
        }
        val plane = image.planes[0]
        val source = plane.buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
        val stride = plane.rowStride / 2
        // Even offsets keep the colour pattern in place
        val x0 = ((srcW - info.width * step) / 2) and 1.inv()
        val y0 = ((srcH - info.height * step) / 2) and 1.inv()
        var at = 0
        for (y in 0 until info.height) {
            val inY = y0 + if (half) ((y shr 1) shl 2) + (y and 1) else y
            source.position(inY * stride + x0)
            // The last pair of a half-size row ends before the full region does
            val count = minOf(line.size, source.remaining())
            source.get(line, 0, count)
            at = pack(frame, at)
        }
        if (frames == 0) firstTime = image.timestamp
        lastTime = image.timestamp
        frames++
        full.add(frame)
    }

    private fun sample(x: Int) = line[if (half) ((x shr 1) shl 2) + (x and 1) else x].toInt() and 0xFFFF

    private fun pack(out: ByteArray, start: Int): Int {
        var at = start
        val width = info.width
        when (info.bits) {
            10 -> for (x in 0 until width step 4) {
                val a = sample(x); val b = sample(x + 1); val c = sample(x + 2); val d = sample(x + 3)
                out[at++] = (a shr 2).toByte()
                out[at++] = (((a and 3) shl 6) or (b shr 4)).toByte()
                out[at++] = (((b and 15) shl 4) or (c shr 6)).toByte()
                out[at++] = (((c and 63) shl 2) or (d shr 8)).toByte()
                out[at++] = d.toByte()
            }
            12 -> for (x in 0 until width step 2) {
                val a = sample(x); val b = sample(x + 1)
                out[at++] = (a shr 4).toByte()
                out[at++] = (((a and 15) shl 4) or (b shr 8)).toByte()
                out[at++] = b.toByte()
            }
            else -> for (x in 0 until width) {
                val a = sample(x)
                out[at++] = a.toByte()
                out[at++] = (a shr 8).toByte()
            }
        }
        return at
    }

    val bytesWritten get() = frames.toLong() * info.frameBytes

    @Synchronized
    private fun shut() { open = false }

    fun stop() {
        shut()
        full.add(end)
        writer.join()
        if (frames > 1) {
            val fps = (frames - 1) * 1e9 / (lastTime - firstTime)
            File(folder, "$name.head").writeBytes(info.header(fps))
        }
    }
}

/** 48 kHz mono WAV recorded next to the frames. */
class WavRecorder(private val file: File) {
    @Volatile private var running = true
    private var worker: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        val rate = 48000
        val size = maxOf(AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT), 32768)
        val mic = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, size * 2)
        if (mic.state != AudioRecord.STATE_INITIALIZED) return mic.release()
        mic.startRecording()
        worker = thread {
            var total = 0
            RandomAccessFile(file, "rw").use { out ->
                out.write(ByteArray(44))
                val chunk = ByteArray(size)
                while (running) {
                    val n = mic.read(chunk, 0, chunk.size)
                    if (n > 0) { out.write(chunk, 0, n); total += n }
                }
                val head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                head.put("RIFF".toByteArray()).putInt(36 + total).put("WAVEfmt ".toByteArray())
                head.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
                head.put("data".toByteArray()).putInt(total)
                out.seek(0)
                out.write(head.array())
            }
            mic.stop()
            mic.release()
        }
    }

    fun stop() {
        running = false
        worker?.join()
    }
}

/** Turns recorded clips into DNG sequences in shared storage, resuming any unfinished ones. */
fun exportClips(resolver: ContentResolver, folder: File, progress: (String) -> Unit) {
    fun add(collection: Uri, name: String, mime: String, path: String): Uri = resolver.insert(collection,
        ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
        })!!

    for (raw in folder.listFiles { f -> f.name.endsWith(".raw") } ?: return) {
        val name = raw.name.removeSuffix(".raw")
        val head = File(folder, "$name.head")
        val state = File(folder, "$name.info")
        if (!head.exists() || !state.exists()) continue
        val (frameBytes, done) = state.readText().split(" ").map { it.toInt() }
        val header = head.readBytes()
        val count = (raw.length() / frameBytes).toInt()
        val data = ByteArray(frameBytes)
        FileInputStream(raw).use { input ->
            input.channel.position(done.toLong() * frameBytes)
            for (i in done until count) {
                var got = 0
                while (got < frameBytes) {
                    val n = input.read(data, got, frameBytes - got)
                    check(n > 0) { "Clip file is short" }
                    got += n
                }
                val uri = add(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "%s_%06d.dng".format(name, i),
                    "image/x-adobe-dng", "DCIM/Ikaris_RAW/$name")
                resolver.openOutputStream(uri)!!.use { it.write(header); it.write(data) }
                state.writeText("$frameBytes ${i + 1}")
                if (i % 10 == 0) progress("Saving DNG ${i + 1} of $count. Keep the app open.")
            }
        }
        val wav = File(folder, "$name.wav")
        if (wav.length() > 44) {
            val uri = add(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "$name.wav", "audio/x-wav", "Music/Ikaris")
            resolver.openOutputStream(uri)!!.use { out -> wav.inputStream().use { it.copyTo(out) } }
        }
        listOf(raw, head, state, wav).forEach { it.delete() }
        progress("Saved $count DNG frames to DCIM/Ikaris_RAW/$name")
    }
}
