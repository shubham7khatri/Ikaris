package com.ikaris.camera

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Gravity
import android.view.WindowManager
import android.widget.*
import org.json.JSONObject
import java.io.FileInputStream
import kotlin.concurrent.thread

/** In-app MCRAW to MP4 converter. */
class RenderActivity : Activity() {
    private lateinit var theme: Theme
    private lateinit var box: LinearLayout
    private var source: Uri? = null
    private var about = "No clip chosen"
    private var status = ""
    private var statusView: TextView? = null
    private var bar: ProgressBar? = null
    private var profile = Profile.REC709
    private var h264 = false
    private var megabits = 50
    private var stops = 0
    private var maxWidth = 4096
    @Volatile private var running = false
    @Volatile private var cancel = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        theme = Theme.load(this)
        box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 60, 40, 60) }
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(box) })
        intent.data?.let { open(it) } ?: build()
    }

    override fun onDestroy() {
        cancel = true
        super.onDestroy()
    }

    private fun text(value: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        setPadding(0, 16, 0, 8)
    }

    private fun button(value: String, selected: Boolean, click: () -> Unit) = TextView(this).apply {
        text = value
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(if (selected) Color.BLACK else Color.WHITE)
        background = theme.shape(this@RenderActivity, 20, if (selected) theme.accent else theme.panel)
        setPadding(36, 22, 36, 22)
        setOnClickListener { click() }
    }

    private fun choices(title: String, options: List<Triple<String, Boolean, () -> Unit>>) {
        box.addView(text(title, 11f, 0xFFAAAAAA.toInt()))
        val row = LinearLayout(this)
        options.forEach { (name, on, pick) ->
            row.addView(button(name, on) { if (!running) { pick(); build() } },
                LinearLayout.LayoutParams(-2, -2).apply { rightMargin = 14 })
        }
        box.addView(HorizontalScrollView(this).apply { addView(row) })
    }

    private fun build() {
        box.removeAllViews()
        box.addView(text("MCRAW renderer", 22f, theme.accent))
        box.addView(button("Choose clip", false) {
            if (!running) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 1)
        })
        box.addView(text(about, 13f))
        choices("PROFILE", Profile.values().map { p -> Triple(p.title, p == profile) { profile = p } })
        choices("CODEC (MP4, 8-bit)", listOf(Triple("HEVC", !h264) { h264 = false }, Triple("H.264", h264) { h264 = true }))
        choices("BITRATE", listOf(30, 50, 80, 100).map { b -> Triple("$b Mbps", b == megabits) { megabits = b } })
        choices("EXPOSURE", listOf(-1, 0, 1, 2).map { s -> Triple(if (s > 0) "+$s" else "$s", s == stops) { stops = s } })
        choices("WIDTH", listOf(4096 to "Original", 1920 to "1920").map { (w, n) -> Triple(n, w == maxWidth) { maxWidth = w } })
        box.addView(text("", 6f))
        box.addView(button(if (running) "Cancel" else "Render", true) { if (running) cancel = true else render() })
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            progressTintList = ColorStateList.valueOf(theme.accent)
            max = 1000
        }
        box.addView(bar)
        statusView = text(status, 13f).also { box.addView(it) }
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        data?.data?.let { open(it) }
    }

    private fun open(uri: Uri) {
        try {
            contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use { channel ->
                    val reader = McrawReader(channel)
                    val meta = JSONObject(reader.frame(0).second)
                    val span = (reader.frames.last()[1] - reader.frames.first()[1]) / 1e9
                    val fps = if (span > 0) (reader.frames.size - 1) / span else 0.0
                    about = "${meta.getInt("width")}×${meta.getInt("height")} · ${reader.frames.size} frames · " +
                        "%.1f fps · %.1f s".format(fps, span)
                }
            }
            source = uri
            status = ""
        } catch (e: Exception) {
            source = null
            about = "Cannot open this file: ${e.message}"
        }
        build()
    }

    private fun say(value: String, permille: Int) = runOnUiThread {
        status = value
        statusView?.text = value
        bar?.progress = permille
    }

    private fun render() {
        val uri = source ?: return say("Choose a clip first", 0)
        val options = RenderOptions(profile, h264, megabits, stops, maxWidth)
        running = true
        cancel = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status = "Preparing…"
        build()
        val name = "IKARIS_${options.profile.name}_${System.currentTimeMillis()}.mp4"
        thread {
            var target: Uri? = null
            var fd: ParcelFileDescriptor? = null
            var input: ParcelFileDescriptor? = null
            try {
                val entry = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/Ikaris")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                })!!
                target = entry
                fd = contentResolver.openFileDescriptor(entry, "rw")!!
                input = contentResolver.openFileDescriptor(uri, "r")!!
                val reader = McrawReader(FileInputStream(input!!.fileDescriptor).channel)
                Renderer(reader, options, fd!!.fileDescriptor, { cancel }) { done, total ->
                    say("Rendering frame $done of $total", done * 1000 / total)
                }.render()
                contentResolver.update(entry, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                status = "Saved Movies/Ikaris/$name"
            } catch (e: Throwable) {
                target?.let { contentResolver.delete(it, null, null) }
                status = "Render failed: ${e.message}"
            } finally {
                fd?.close()
                input?.close()
            }
            runOnUiThread {
                running = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                build()
            }
        }
    }
}
