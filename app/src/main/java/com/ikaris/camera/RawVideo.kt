package com.ikaris.camera

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.Image
import android.media.MediaRecorder
import android.os.SystemClock
import java.io.OutputStream
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

private class Buffers(pixelCount: Int, bound: Int) {
    val pixels = ShortArray(pixelCount)
    val encoded = ByteArray(bound)
}

private class Packet(val frame: Future<Int>?, val buffers: Buffers?, val json: String,
                     val audio: ByteArray?, val timestamp: Long)

/**
 * Crops (and in half mode skips every other colour quad of) each RAW frame, compresses it on
 * several cores and appends it to an MCRAW stream. Frames are dropped, and counted, if the
 * phone falls behind.
 */
class McrawRecorder(private val out: OutputStream, cameraJson: String, private val width: Int,
                    private val height: Int, private val srcW: Int, private val srcH: Int,
                    private val half: Boolean) {
    private val count = (240_000_000 / (width * height * 4)).coerceIn(4, 16)
    private val free = ArrayBlockingQueue<Buffers>(count)
    private val queue = LinkedBlockingQueue<Packet>()
    private val end = Packet(null, null, "", null, 0)
    private val encoders = Executors.newFixedThreadPool(4)
    private val writer = McrawWriter(out, cameraJson)
    private val startMillis = System.currentTimeMillis()
    private val step = if (half) 2 else 1
    private val line = ShortArray(width * step)
    @Volatile private var open = true
    @Volatile var frames = 0
        private set
    @Volatile var dropped = 0
        private set
    @Volatile var bytesWritten = 0L
        private set
    @Volatile var failed: String? = null
        private set
    private val output: Thread

    init {
        repeat(count) { free.add(Buffers(width * height, FrameCodec.bound(width, height))) }
        output = thread {
            while (true) {
                val packet = queue.take()
                if (packet === end) break
                try {
                    if (failed == null && packet.audio != null) writer.audio(packet.audio, packet.timestamp)
                    if (failed == null && packet.frame != null) {
                        val length = packet.frame.get()
                        writer.frame(packet.buffers!!.encoded, length, packet.json, packet.timestamp)
                        bytesWritten += length
                    }
                } catch (e: Exception) {
                    failed = e.message ?: "Write failed"
                }
                packet.buffers?.let { free.add(it) }
            }
        }
    }

    @Synchronized
    fun accept(image: Image, json: String) {
        if (!open || failed != null) return
        val buffers = free.poll()
        if (buffers == null) {
            dropped++
            return
        }
        val plane = image.planes[0]
        val source = plane.buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
        val stride = plane.rowStride / 2
        // Even offsets keep the colour pattern in place
        val x0 = ((srcW - width * step) / 2).coerceAtLeast(0) and 1.inv()
        val y0 = ((srcH - height * step) / 2).coerceAtLeast(0) and 1.inv()
        for (y in 0 until height) {
            val inY = y0 + if (half) ((y shr 1) shl 2) + (y and 1) else y
            source.position(inY * stride + x0)
            if (!half) source.get(buffers.pixels, y * width, width) else {
                source.get(line, 0, minOf(line.size, source.remaining()))
                var from = 0
                var to = y * width
                for (x in 0 until width step 2) {
                    buffers.pixels[to++] = line[from]
                    buffers.pixels[to++] = line[from + 1]
                    from += 4
                }
            }
        }
        frames++
        val task = encoders.submit<Int> { FrameCodec.encode(buffers.pixels, width, height, buffers.encoded) }
        queue.add(Packet(task, buffers, json, null, image.timestamp))
    }

    fun audio(data: ByteArray, timestamp: Long) {
        if (open) queue.add(Packet(null, null, "", data, timestamp))
    }

    @Synchronized
    private fun shut() { open = false }

    /** Finishes the file. Returns false if it could not be completed. */
    fun stop(): Boolean {
        shut()
        queue.add(end)
        output.join()
        encoders.shutdown()
        return try {
            writer.finish(startMillis)
            out.close()
            failed == null && frames > 0
        } catch (e: Exception) {
            failed = e.message ?: "Write failed"
            false
        }
    }
}

/** 48 kHz mono, stamped with the same clock as the camera frames. */
class McrawAudio(private val target: McrawRecorder, private val bootClock: Boolean) {
    @Volatile private var running = true
    private var worker: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        val rate = 48000
        val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val mic = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, 32768) * 2)
        if (mic.state != AudioRecord.STATE_INITIALIZED) return mic.release()
        mic.startRecording()
        worker = thread {
            val chunk = ByteArray(8192)
            while (running) {
                val n = mic.read(chunk, 0, chunk.size)
                if (n <= 0) continue
                val now = if (bootClock) SystemClock.elapsedRealtimeNanos() else System.nanoTime()
                target.audio(chunk.copyOf(n), now - n / 2 * 1_000_000_000L / rate)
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
