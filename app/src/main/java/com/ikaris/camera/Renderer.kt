package com.ikaris.camera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES30
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class Profile(val title: String, val gamut: FloatArray) {
    REC709("Rec.709", ColorMath.REC709),
    CINEON("Cineon", ColorMath.REC709),
    SLOG3("S-Log3", ColorMath.SGAMUT3_CINE),
    LOGC("LogC3", ColorMath.ALEXA_WIDE),
    VLOG("V-Log", ColorMath.V_GAMUT),
    IKARIS("Ikaris Log", ColorMath.REC709)
}

class RenderOptions(val profile: Profile, val h264: Boolean, val megabits: Int, val stops: Int, val maxWidth: Int)

private const val VERTEX = """#version 300 es
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}"""

private const val FRAGMENT = """#version 300 es
precision highp float;
precision highp int;
precision highp usampler2D;
uniform usampler2D raw;
uniform ivec2 size;
uniform vec2 scale;
uniform int outHeight;
uniform ivec4 cfa;
uniform vec4 black;
uniform float white;
uniform vec3 neutral;
uniform mat3 matrix;
uniform float gain;
uniform int profile;
out vec4 color;

int channel(ivec2 p) { return cfa[(p.y & 1) * 2 + (p.x & 1)]; }

float at(ivec2 p) {
    // Mirror at the borders so the colour pattern is kept
    if (p.x < 0) p.x = -p.x;
    if (p.y < 0) p.y = -p.y;
    if (p.x >= size.x) p.x = 2 * size.x - 2 - p.x;
    if (p.y >= size.y) p.y = 2 * size.y - 2 - p.y;
    float level = black[(p.y & 1) * 2 + (p.x & 1)];
    return max(float(texelFetch(raw, p, 0).r) - level, 0.0) / (white - level);
}

float curve(float x) {
    x = max(x, 0.0);
    if (profile == 0) return x < 0.018 ? 4.5 * x : 1.099 * pow(x, 0.45) - 0.099;
    if (profile == 1) return (685.0 + 300.0 * log(x * (1.0 - 0.0108) + 0.0108) / log(10.0)) / 1023.0;
    if (profile == 2) return x >= 0.01125
        ? (420.0 + log((x + 0.01) / 0.19) / log(10.0) * 261.5) / 1023.0
        : (x * (171.2102946929 - 95.0) / 0.01125 + 95.0) / 1023.0;
    if (profile == 3) return x > 0.010591
        ? 0.247190 * log(5.555556 * x + 0.052272) / log(10.0) + 0.385537
        : 5.367655 * x + 0.092809;
    if (profile == 4) return x < 0.01 ? 5.6 * x + 0.125 : 0.241514 * log(x + 0.00873) / log(10.0) + 0.598206;
    return log(1.0 + 60.0 * x) / log(61.0);
}

void main() {
    ivec2 p = ivec2(int(gl_FragCoord.x * scale.x), int((float(outHeight) - gl_FragCoord.y) * scale.y));
    p = clamp(p, ivec2(0), size - 1);
    ivec2 dx = ivec2(1, 0);
    ivec2 dy = ivec2(0, 1);
    vec3 rgb = vec3(0.0);
    int c = channel(p);
    rgb[c] = at(p);
    if (c == 1) {
        rgb[channel(p + dx)] = (at(p - dx) + at(p + dx)) * 0.5;
        rgb[channel(p + dy)] = (at(p - dy) + at(p + dy)) * 0.5;
    } else {
        rgb.g = (at(p - dx) + at(p + dx) + at(p - dy) + at(p + dy)) * 0.25;
        rgb[2 - c] = (at(p - dx - dy) + at(p + dx - dy) + at(p - dx + dy) + at(p + dx + dy)) * 0.25;
    }
    rgb = min(rgb / neutral, vec3(1.0));
    rgb = matrix * rgb * gain;
    color = vec4(curve(rgb.r), curve(rgb.g), curve(rgb.b), 1.0);
}"""

private class Sample(val data: ByteArray, val timeUs: Long, val flags: Int)

private fun JSONArray.floats() = FloatArray(length()) { getDouble(it).toFloat() }

/** Turns an MCRAW clip into an MP4. Runs on the caller's thread. */
class Renderer(private val reader: McrawReader, private val options: RenderOptions,
               private val output: FileDescriptor, private val cancelled: () -> Boolean,
               private val progress: (Int, Int) -> Unit) {
    private val camera = JSONObject(reader.cameraJson)
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxing = false

    fun render() {
        val count = reader.frames.size
        require(count > 0) { "The clip has no frames" }
        val first = JSONObject(reader.frame(0).second)
        val width = first.getInt("width")
        val height = first.getInt("height")
        val scale = minOf(1f, options.maxWidth / width.toFloat())
        val outW = (width * scale / 16).toInt() * 16
        val outH = (height * scale / 16).toInt() * 16
        val start = reader.frames.first()[1]
        val span = reader.frames.last()[1] - start
        val fps = if (count > 1 && span > 0) Math.round((count - 1) * 1e9 / span).toInt() else 30

        val sound = encodeAudio(start)

        val mime = if (options.h264) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC
        val format = MediaFormat.createVideoFormat(mime, outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, options.megabits * 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        val codec = MediaCodec.createEncoderByType(mime)
        val muxer = MediaMuxer(output, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var display = EGL14.EGL_NO_DISPLAY
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val input = codec.createInputSurface()
            codec.start()
            muxer.setOrientationHint(camera.optInt("orientationDegrees", 0))

            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { "No EGL" }
            val wanted = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, 0x3142, 1, EGL14.EGL_NONE)
            val configs = arrayOfNulls<EGLConfig>(1)
            val found = IntArray(1)
            check(EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, found, 0) && found[0] > 0) { "No EGL config" }
            val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            val window = EGL14.eglCreateWindowSurface(display, configs[0], input, intArrayOf(EGL14.EGL_NONE), 0)
            EGL14.eglMakeCurrent(display, window, window, context)
            val program = setUpProgram(width, height, outW, outH)

            val pixels = ShortArray(width * height)
            val upload = ByteBuffer.allocateDirect(width * height * 2).order(ByteOrder.nativeOrder())
            val info = MediaCodec.BufferInfo()
            for (i in 0 until count) {
                if (cancelled()) error("Cancelled")
                val (data, json) = reader.frame(i)
                val meta = JSONObject(json)
                FrameCodec.decode(data, width, height, pixels)
                upload.clear()
                upload.asShortBuffer().put(pixels)
                GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, width, height,
                    GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, upload)
                setColor(program, meta.getJSONArray("asShotNeutral").floats())
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
                check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "The graphics processor rejected the frame" }
                EGLExt.eglPresentationTimeANDROID(display, window, reader.frames[i][1] - start)
                EGL14.eglSwapBuffers(display, window)
                drain(codec, muxer, info, sound, false)
                progress(i + 1, count)
            }
            codec.signalEndOfInputStream()
            drain(codec, muxer, info, sound, true)
            if (muxing && sound != null) sound.second.forEach {
                val out = MediaCodec.BufferInfo()
                out.set(0, it.data.size, it.timeUs, it.flags)
                muxer.writeSampleData(audioTrack, ByteBuffer.wrap(it.data), out)
            }
            muxer.stop()
        } finally {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglTerminate(display)
            }
            codec.release()
            muxer.release()
        }
    }

    private fun setUpProgram(width: Int, height: Int, outW: Int, outH: Int): Int {
        fun shader(type: Int, source: String): Int {
            val id = GLES30.glCreateShader(type)
            GLES30.glShaderSource(id, source)
            GLES30.glCompileShader(id)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "Shader: " + GLES30.glGetShaderInfoLog(id) }
            return id
        }
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, shader(GLES30.GL_VERTEX_SHADER, VERTEX))
        GLES30.glAttachShader(program, shader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT))
        GLES30.glLinkProgram(program)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Shader link failed" }
        GLES30.glUseProgram(program)

        val texture = IntArray(1)
        GLES30.glGenTextures(1, texture, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_R16UI, width, height)
        GLES30.glViewport(0, 0, outW, outH)

        fun at(name: String) = GLES30.glGetUniformLocation(program, name)
        val order = when (camera.getString("sensorArrangment")) {
            "bggr" -> intArrayOf(2, 1, 1, 0)
            "grbg" -> intArrayOf(1, 0, 2, 1)
            "gbrg" -> intArrayOf(1, 2, 0, 1)
            else -> intArrayOf(0, 1, 1, 2)
        }
        val black = camera.getJSONArray("blackLevel").floats()
        GLES30.glUniform1i(at("raw"), 0)
        GLES30.glUniform2i(at("size"), width, height)
        GLES30.glUniform2f(at("scale"), width / outW.toFloat(), height / outH.toFloat())
        GLES30.glUniform1i(at("outHeight"), outH)
        GLES30.glUniform4i(at("cfa"), order[0], order[1], order[2], order[3])
        GLES30.glUniform4f(at("black"), black[0], black[1], black[2], black[3])
        GLES30.glUniform1f(at("white"), camera.getDouble("whiteLevel").toFloat())
        GLES30.glUniform1f(at("gain"), Math.pow(2.0, options.stops.toDouble()).toFloat())
        GLES30.glUniform1i(at("profile"), options.profile.ordinal)
        return program
    }

    private fun setColor(program: Int, neutral: FloatArray) {
        val forward = camera.optJSONArray("forwardMatrix1")?.floats()
        val color = camera.getJSONArray("colorMatrix1").floats()
        val m = ColorMath.cameraToGamut(forward, color, neutral, options.profile.gamut)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "neutral"), neutral[0], neutral[1], neutral[2])
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(program, "matrix"), 1, true, m, 0)
    }

    private fun drain(codec: MediaCodec, muxer: MediaMuxer, info: MediaCodec.BufferInfo,
                      sound: Pair<MediaFormat, List<Sample>>?, toEnd: Boolean) {
        var waits = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (toEnd) 20_000L else 0L)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!toEnd) return
                check(++waits < 500) { "The video encoder stopped responding" }
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                videoTrack = muxer.addTrack(codec.outputFormat)
                if (sound != null) audioTrack = muxer.addTrack(sound.first)
                muxer.start()
                muxing = true
            } else if (index >= 0) {
                val data = codec.getOutputBuffer(index)!!
                if (info.size > 0 && muxing && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)
                    muxer.writeSampleData(videoTrack, data, info)
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        }
    }

    /** AAC from the clip's PCM, trimmed to start with the first frame. */
    private fun encodeAudio(start: Long): Pair<MediaFormat, List<Sample>>? {
        if (reader.audio.isEmpty()) return null
        val rate = camera.getJSONObject("extraData").getInt("audioSampleRate")
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val samples = ArrayList<Sample>()
        var output: MediaFormat? = null
        val info = MediaCodec.BufferInfo()
        var ended = false
        fun collect(wait: Long) {
            while (true) {
                val index = codec.dequeueOutputBuffer(info, wait)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) output = codec.outputFormat
                else if (index < 0) return
                else {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val bytes = ByteArray(info.size)
                        codec.getOutputBuffer(index)!!.apply { position(info.offset); get(bytes) }
                        samples.add(Sample(bytes, info.presentationTimeUs, info.flags))
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { ended = true; return }
                }
            }
        }
        fun feed(data: ByteArray, timeUs: Long, flags: Int) {
            var tries = 0
            while (true) {
                val index = codec.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    codec.getInputBuffer(index)!!.apply { clear(); put(data) }
                    codec.queueInputBuffer(index, 0, data.size, timeUs, flags)
                    return
                }
                collect(0)
                check(++tries < 500) { "The audio encoder stopped responding" }
            }
        }
        var written = 0L
        for (i in reader.audio.indices) {
            if (reader.audio[i][1] < start) continue
            val chunk = reader.audioChunk(i)
            feed(chunk, written * 1_000_000 / rate, 0)
            written += chunk.size / 2
            collect(0)
        }
        feed(ByteArray(0), written * 1_000_000 / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        var tries = 0
        while (!ended && tries++ < 500) collect(10_000)
        codec.release()
        return output?.let { it to samples }
    }
}
